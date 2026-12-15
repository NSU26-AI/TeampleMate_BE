package com.teamplemate.timetable;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.room.dto.BusySlot;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.service.BusySlotService;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.timetable.repository.ScheduleEventRepository;
import com.teamplemate.user.service.UserService;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@AutoConfigureMockMvc
@Import(PostgresTestConfig.class)
class TimetableConfirmApiTest {
    private static final String BASE = "/api/v1/users/me/timetables";
    private static final String WEEKLY = """
            {"kind":"CLASS","title":"자료구조","location":"101호","recurrence":"WEEKLY",
             "dayOfWeek":2,"startTime":"09:00","endTime":"10:30","validFrom":"2026-09-01",
             "validUntil":"2026-12-31","timezone":"Asia/Seoul"}
            """;
    private static final String ONCE = """
            {"kind":"CLASS","title":"보강","recurrence":"ONCE","startsAt":"2026-11-02T09:00:00+09:00",
             "endsAt":"2026-11-02T10:00:00+09:00","timezone":"Asia/Seoul"}
            """;
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired JsonMapper json;
    @Autowired RoomCreationService rooms;
    @Autowired BusySlotService busySlots;
    @MockitoSpyBean ScheduleEventRepository events;
    private long user;
    private long other;

    @BeforeEach
    void setup() {
        user = users.signIn("confirm-owner-" + UUID.randomUUID(), "시간표본인");
        other = users.signIn("confirm-other-" + UUID.randomUUID(), "다른사람");
    }

    @Test
    void confirmsFullEditedListAndArchivesPreviousWithoutChangingOtherUsers() throws Exception {
        long old = timetable(user, 1, "CONFIRMED");
        long draft = timetable(user, 2, "DRAFT");
        long foreign = timetable(other, 1, "CONFIRMED");
        long oldEvent = event(old, user);
        long draftEvent = event(draft, user);
        long foreignEvent = event(foreign, other);
        String response = submit(user, draft, key(), body(2, WEEKLY, ONCE)).andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(Long.toString(draft))).andExpect(jsonPath("$.state").value("CONFIRMED"))
                .andExpect(jsonPath("$.version").value(3)).andExpect(jsonPath("$.events.length()").value(2))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse().getContentAsString();
        var tree = json.readTree(response);
        assertThat(tree.get("events").get(0).get("title").asString()).isEqualTo("자료구조");
        assertThat(tree.get("events").get(1).get("startsAt").asString()).isEqualTo("2026-11-02T00:00:00Z");
        assertThat(tree.get("events").get(0).get("validUntil").asString()).isEqualTo("2026-12-31");
        assertThat(state(old)).isEqualTo("ARCHIVED");
        assertThat(state(foreign)).isEqualTo("CONFIRMED");
        assertThat(eventExists(oldEvent)).isTrue();
        assertThat(eventExists(draftEvent)).isFalse();
        assertThat(eventExists(foreignEvent)).isTrue();
        assertThat(jdbc.queryForObject("SELECT confirmed_at IS NOT NULL FROM timetables WHERE id = ?", Boolean.class, draft)).isTrue();
        assertThat(getOwn("/current").andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).isEqualTo(response);
        assertThat(getOwn("/" + draft).andReturn().getResponse().getContentAsString()).isEqualTo(response);
    }

    @Test
    void editingConfirmedCreatesNewVersionAndKeepsArchivedSnapshot() throws Exception {
        long draft = timetable(user, 1, "DRAFT");
        String first = submit(user, draft, key(), body(1, WEEKLY)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        int version = json.readTree(first).get("version").intValue();
        String next = submit(user, draft, key(), body(version, ONCE)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        long revision = Long.parseLong(json.readTree(next).get("id").asString());
        assertThat(revision).isNotEqualTo(draft);
        assertThat(json.readTree(next).get("version").intValue()).isEqualTo(version + 1);
        assertThat(state(draft)).isEqualTo("ARCHIVED");
        getOwn("/" + draft).andExpect(status().isOk()).andExpect(jsonPath("$.events[0].title").value("자료구조"));
        error(submit(user, draft, key(), body(version, WEEKLY)), 409, "VERSION_CONFLICT");
        getOwn("/current").andExpect(jsonPath("$.id").value(Long.toString(revision)));
    }

    @Test
    void idempotentReplayReturnsOriginalResponseAndChangedBodyIsRejected() throws Exception {
        long draft = timetable(user, 1, "DRAFT");
        String key = key();
        String input = body(1, WEEKLY);
        String first = submit(user, draft, key, input).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String replay = submit(user, draft, key, input).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(replay).isEqualTo(first);
        error(submit(user, draft, key, body(1, ONCE)), 409, "IDEMPOTENCY_KEY_REUSED");
        error(submit(user, draft, key(), input), 409, "VERSION_CONFLICT");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM timetables WHERE user_id = ?", Integer.class, user)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM schedule_events WHERE timetable_id = ?", Integer.class, draft)).isEqualTo(1);
    }

    @Test
    void emptyListCanBeConfirmed() throws Exception {
        long draft = timetable(user, 1, "DRAFT");
        event(draft, user);
        submit(user, draft, key(), body(1)).andExpect(status().isOk()).andExpect(jsonPath("$.events").isEmpty());
        assertThat(state(draft)).isEqualTo("CONFIRMED");
    }

    @Test
    void optionalEmptyLocationAndFractionalOffsetArePreservedAtDatabasePrecision() throws Exception {
        long draft = timetable(user, 1, "DRAFT");
        String once = ONCE.replace("\"kind\":", "\"location\":\"\",\"kind\":")
                .replace("09:00:00+09:00", "09:00:00.123456789+09:00");
        String response = submit(user, draft, key(), body(1, once)).andExpect(status().isOk())
                .andExpect(jsonPath("$.events[0].location").value(""))
                .andExpect(jsonPath("$.events[0].startsAt").value("2026-11-02T00:00:00.123456Z"))
                .andReturn().getResponse().getContentAsString();
        assertThat(getOwn("/current").andReturn().getResponse().getContentAsString()).isEqualTo(response);
    }

    @ParameterizedTest
    @ValueSource(strings = {"UTC", "Asia/Seoul"})
    void weeklyLocalTimesArePersistedUnchangedAcrossJvmTimezones(String timezone) throws Exception {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(timezone));
            long draft = timetable(user, 1, "DRAFT");

            submit(user, draft, key(), body(1, WEEKLY)).andExpect(status().isOk());

            assertThat(jdbc.queryForObject("SELECT start_time::text FROM schedule_events WHERE timetable_id = ?",
                    String.class, draft)).isEqualTo("09:00:00");
            assertThat(jdbc.queryForObject("SELECT end_time::text FROM schedule_events WHERE timetable_id = ?",
                    String.class, draft)).isEqualTo("10:30:00");
            long roomId = Long.parseLong(rooms.create(user, key(), new RoomInput("현지 시각 확인",
                    OffsetDateTime.parse("2027-01-01T00:00:00Z"), "Asia/Seoul", "방장별명", true, true)).body().id());
            long memberId = jdbc.queryForObject("SELECT id FROM room_members WHERE room_id = ?", Long.class, roomId);
            assertThat(busySlots.busySlots(roomId, Instant.parse("2026-12-15T00:00:00Z"),
                    Instant.parse("2026-12-15T02:00:00Z")))
                    .containsExactly(new BusySlot(Long.toString(memberId),
                            Instant.parse("2026-12-15T00:00:00Z"), Instant.parse("2026-12-15T01:30:00Z")));
        } finally {
            TimeZone.setDefault(original);
        }
    }

    @Test
    void authenticationOwnershipAndRequestHeadersAreEnforced() throws Exception {
        long draft = timetable(user, 1, "DRAFT");
        String path = path(draft);
        error(mvc.perform(put(path).contentType("application/json").content(body(1, WEEKLY))), 401, "UNAUTHENTICATED");
        error(mvc.perform(put(path).header("Authorization", bearer(user)).contentType("application/json")
                .content(body(1, WEEKLY))), 400, "VALIDATION_ERROR");
        error(submit(user, draft, " ", body(1, WEEKLY)), 400, "VALIDATION_ERROR");
        error(submit(other, draft, key(), body(1, WEEKLY)), 404, "RESOURCE_NOT_FOUND");
        error(submit(user, Long.MAX_VALUE, key(), body(1, WEEKLY)), 404, "RESOURCE_NOT_FOUND");
        error(mvc.perform(put(BASE + "/01/confirmation").header("Authorization", bearer(user))
                .header("Idempotency-Key", key()).contentType("application/json").content(body(1, WEEKLY))), 400, "VALIDATION_ERROR");
        jdbc.update("UPDATE users SET status = 'WITHDRAWN' WHERE id = ?", user);
        error(submit(user, draft, key(), body(1, WEEKLY)), 401, "UNAUTHENTICATED");
        assertThat(state(draft)).isEqualTo("DRAFT");
    }

    @ParameterizedTest
    @MethodSource("invalidBodies")
    void invalidRequestsDoNotChangeTheDraft(String input) throws Exception {
        long draft = timetable(user, 1, "DRAFT");
        long original = event(draft, user);
        var response = submit(user, draft, key(), input).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.requestId").isString()).andExpect(jsonPath("$.fieldErrors").isArray())
                .andReturn().getResponse().getContentAsString();
        assertThat(json.readTree(response).get("code").asString()).isIn("VALIDATION_ERROR", "INVALID_FIELD_COMBINATION");
        assertThat(state(draft)).isEqualTo("DRAFT");
        assertThat(eventExists(original)).isTrue();
    }

    static Stream<String> invalidBodies() {
        String weekly = WEEKLY.strip();
        String once = ONCE.strip();
        return Stream.of("null", "[]", "{}", "{", body(0, weekly), body(1, weekly).replace("\"version\":1", "\"version\":\"1\""),
                body(1, weekly).replace("\"version\":1", "\"version\":1.5"),
                body(1, weekly).replace("\"version\":1", "\"version\":1,\"version\":1"),
                body(1, weekly).replace("\"kind\":\"CLASS\"", "\"kind\":\"CLASS\",\"kind\":\"CLASS\""),
                body(1, weekly) + " {}", body(1, weekly).replace("\"events\":[", "\"extra\":true,\"events\":["),
                body(1, weekly.replace("CLASS", "WORK")), body(1, weekly.replace("자료구조", " ")),
                body(1, weekly.replace("자료구조", "가".repeat(201))), body(1, weekly.replace("Asia/Seoul", "Not/AZone")),
                body(1, weekly.replace("\"dayOfWeek\":2", "\"dayOfWeek\":0")),
                body(1, weekly.replace("\"dayOfWeek\":2", "\"dayOfWeek\":2.5")),
                body(1, weekly.replace("09:00", "24:00")), body(1, weekly.replace("10:30", "08:00")),
                body(1, weekly.replace("2026-12-31", "2026-08-31")), body(1, weekly.replace("2026-09-01", "2026-02-30")),
                body(1, weekly.replace("\"validFrom\":\"2026-09-01\",", "")),
                body(1, weekly.replace("\"kind\":", "\"startsAt\":\"2026-11-02T00:00:00Z\",\"kind\":")),
                body(1, once.replace("+09:00", "")), body(1, once.replace("10:00:00", "08:00:00")),
                body(1, once.replace("2026-11-02", "+999999999-11-02")),
                body(1, once.replace("2026-11-02", "0000-11-02")),
                body(1, once.replace("\"kind\":", "\"dayOfWeek\":1,\"kind\":")),
                body(1, once.replace("\"kind\":", "\"location\":null,\"kind\":")),
                body(1, "null"), "{\"version\":1,\"events\":null}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"QUEUED", "RUNNING"})
    void pendingRecognitionCannotBeOverwritten(String status) throws Exception {
        long draft = timetable(user, 1, "DRAFT");
        jdbc.update("""
                INSERT INTO jobs(owner_user_id, kind, resource_id, status, created_at, updated_at)
                VALUES (?, 'TIMETABLE_PARSE', ?, ?, now(), now())
                """, user, draft, status);
        error(submit(user, draft, key(), body(1, WEEKLY)), 409, "INVALID_STATE");
        assertThat(state(draft)).isEqualTo("DRAFT");
        jdbc.update("UPDATE jobs SET status = 'FAILED' WHERE owner_user_id = ? AND resource_id = ?", user, draft);
        submit(user, draft, key(), body(1, WEEKLY)).andExpect(status().isOk());
    }

    @Test
    void concurrentDifferentKeysCannotConfirmSameVersionTwice() throws Exception {
        long draft = timetable(user, 1, "DRAFT");
        try (var pool = Executors.newFixedThreadPool(2)) {
            var gate = new CountDownLatch(1);
            java.util.concurrent.Callable<Integer> action = () -> {
                gate.await();
                return submit(user, draft, key(), body(1, WEEKLY)).andReturn().getResponse().getStatus();
            };
            var a = pool.submit(action); var b = pool.submit(action); gate.countDown();
            assertThat(java.util.List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM timetables WHERE user_id = ? AND state = 'CONFIRMED'", Integer.class, user)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM schedule_events WHERE timetable_id = ?", Integer.class, draft)).isEqualTo(1);
    }

    @Test
    void failedEventSaveRollsBackArchiveVersionEventsAndIdempotencyRecord() throws Exception {
        long old = timetable(user, 1, "CONFIRMED");
        long draft = timetable(user, 2, "DRAFT");
        long previous = event(draft, user);
        String key = key();
        doThrow(new IllegalStateException("private failure")).when(events).saveAllAndFlush(any());
        try {
            String response = error(submit(user, draft, key, body(2, WEEKLY)), 500, "INTERNAL_ERROR");
            assertThat(response).doesNotContain("private failure");
        } finally {
            reset(events);
        }
        assertThat(state(old)).isEqualTo("CONFIRMED");
        assertThat(state(draft)).isEqualTo("DRAFT");
        assertThat(jdbc.queryForObject("SELECT version FROM timetables WHERE id = ?", Integer.class, draft)).isEqualTo(2);
        assertThat(eventExists(previous)).isTrue();
        submit(user, draft, key, body(2, WEEKLY)).andExpect(status().isOk());
    }

    private long timetable(long owner, int version, String state) {
        return jdbc.queryForObject("""
                INSERT INTO timetables(user_id, version, state, created_at, updated_at)
                VALUES (?, ?, ?, now(), now()) RETURNING id
                """, Long.class, owner, version, state);
    }
    private long event(long timetable, long owner) {
        return jdbc.queryForObject("""
                INSERT INTO schedule_events(user_id, timetable_id, kind, title, recurrence, day_of_week,
                    start_time, end_time, timezone, created_at, updated_at)
                VALUES (?, ?, 'CLASS', '기존 수업', 'WEEKLY', 1, '09:00', '10:00', 'Asia/Seoul', now(), now()) RETURNING id
                """, Long.class, owner, timetable);
    }
    private String state(long id) { return jdbc.queryForObject("SELECT state FROM timetables WHERE id = ?", String.class, id); }
    private boolean eventExists(long id) { return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM schedule_events WHERE id = ?)", Boolean.class, id)); }
    private String key() { return UUID.randomUUID().toString(); }
    private String bearer(long owner) { return "Bearer " + tokens.issue(owner).accessToken(); }
    private String path(long id) { return BASE + "/" + id + "/confirmation"; }
    private static String body(int version, String... events) {
        return "{\"version\":" + version + ",\"events\":[" + String.join(",", events) + "]}";
    }
    private ResultActions submit(long owner, long id, String key, String body) throws Exception {
        return mvc.perform(put(path(id)).header("Authorization", bearer(owner)).header("Idempotency-Key", key)
                .contentType("application/json").content(body));
    }
    private ResultActions getOwn(String suffix) throws Exception {
        return mvc.perform(get(BASE + suffix).header("Authorization", bearer(user)));
    }
    private String error(ResultActions result, int status, String code) throws Exception {
        return result.andExpect(status().is(status)).andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.requestId").isString()).andExpect(jsonPath("$.fieldErrors").isArray())
                .andReturn().getResponse().getContentAsString();
    }
}
