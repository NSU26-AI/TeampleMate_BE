package com.teamplemate.timetable;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.file.service.TimetableUploadService;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.timetable.dto.FileInput;
import com.teamplemate.timetable.port.TimetableParsePort.Event;
import com.teamplemate.timetable.repository.ScheduleEventRepository;
import com.teamplemate.timetable.service.TimetableStartService;
import com.teamplemate.timetable.service.TimetableWorker;
import com.teamplemate.user.service.UserService;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(properties = "teamplemate.timetable.auto-start=false")
@AutoConfigureMockMvc
@Import({PostgresTestConfig.class, TimetableTestConfig.class})
class TimetableVersionApiTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired TimetableUploadService uploads;
    @Autowired TimetableStartService start;
    @Autowired TimetableWorker worker;
    @Autowired TimetableTestConfig.Storage storage;
    @Autowired TimetableTestConfig.Parser ai;
    @MockitoSpyBean ScheduleEventRepository events;
    private long user;
    private long other;
    private long job;
    private long timetable;
    private String file;

    @BeforeEach
    void setup() throws Exception {
        storage.reset(); ai.reset();
        user = users.signIn("read-time-" + UUID.randomUUID(), "시간표본인");
        other = users.signIn("read-other-" + UUID.randomUUID(), "다른사람");
        var bytes = new ByteArrayOutputStream(); ImageIO.write(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "png", bytes);
        file = uploads.upload(user, UUID.randomUUID().toString(), "TIMETABLE", null,
                new MockMultipartFile("file", "개인 원본.png", "image/png", bytes.toByteArray())).body().id();
        job = queue(); timetable = resource(job);
    }

    @Test
    void parsedDraftReturnsStoredEventIdsAndOnlyContractFieldsWithoutWritesOrExternalCalls() throws Exception {
        ai.events = List.of(new Event("수요일 수업", 3, "11:00", "12:00", null),
                new Event("월요일 수업", 1, "09:00", "10:00", "101호"));
        complete(job);
        var before = jdbc.queryForMap("SELECT * FROM timetables WHERE id = ?", timetable);
        var rows = jdbc.queryForList("SELECT * FROM schedule_events WHERE timetable_id = ? ORDER BY id", timetable);
        String response = own().andExpect(status().isOk()).andExpect(jsonPath("$.state").value("DRAFT"))
                .andExpect(jsonPath("$.version").value(1)).andExpect(jsonPath("$.id").value(Long.toString(timetable)))
                .andExpect(jsonPath("$.events[0].title").value("월요일 수업"))
                .andExpect(jsonPath("$.events[1].title").value("수요일 수업"))
                .andExpect(header().string("Cache-Control", "no-store")).andExpect(header().exists("X-Request-Id"))
                .andReturn().getResponse().getContentAsString();
        var body = json.readTree(response); assertThat(body.size()).isEqualTo(4);
        var first = body.get("events").get(0);
        assertThat(first.get("id").isString()).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM schedule_events WHERE id = ? AND timetable_id = ?", Integer.class,
                Long.parseLong(first.get("id").asString()), timetable)).isEqualTo(1);
        assertThat(first.get("kind").asString()).isEqualTo("CLASS"); assertThat(first.get("recurrence").asString()).isEqualTo("WEEKLY");
        assertThat(first.get("timezone").asString()).isEqualTo("Asia/Seoul"); assertThat(first.get("startTime").asString()).isEqualTo("09:00");
        assertThat(first.get("location").asString()).isEqualTo("101호");
        assertThat(body.get("events").get(1).has("location")).isFalse();
        assertThat(first.has("validFrom")).isFalse(); assertThat(first.has("startsAt")).isFalse();
        assertThat(response).doesNotContain("parsedResult", "sourceFileId", "ownerUserId", "storageKey", "modelId", "attempt", "confirmedAt");
        assertThat(own().andReturn().getResponse().getContentAsString()).isEqualTo(response);
        assertThat(jdbc.queryForMap("SELECT * FROM timetables WHERE id = ?", timetable)).isEqualTo(before);
        assertThat(jdbc.queryForList("SELECT * FROM schedule_events WHERE timetable_id = ? ORDER BY id", timetable)).isEqualTo(rows);
        assertThat(ai.calls.get()).isEqualTo(1); assertThat(storage.reads.get()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"QUEUED", "RUNNING", "FAILED"})
    void unrecognizedOrFailedDraftHasEmptyEventsWithoutTriggeringAi(String status) throws Exception {
        jdbc.update("UPDATE jobs SET status = ? WHERE id = ?", status, job);
        own().andExpect(status().isOk()).andExpect(jsonPath("$.events").isEmpty()).andExpect(jsonPath("$.state").value("DRAFT"));
        assertThat(ai.calls.get()).isZero(); assertThat(storage.reads.get()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"DRAFT", "CONFIRMED", "ARCHIVED"})
    void ownerCanReadEveryVersionStateAndStoredTimezone(String state) throws Exception {
        complete(job);
        jdbc.update("UPDATE timetables SET state = ? WHERE id = ?", state, timetable);
        jdbc.update("UPDATE schedule_events SET timezone = 'Asia/Tokyo', valid_from = '2026-09-01', valid_until = '2026-12-31' WHERE timetable_id = ?", timetable);
        own().andExpect(status().isOk()).andExpect(jsonPath("$.state").value(state))
                .andExpect(jsonPath("$.events[0].timezone").value("Asia/Tokyo"))
                .andExpect(jsonPath("$.events[0].validFrom").value("2026-09-01"))
                .andExpect(jsonPath("$.events[0].validUntil").value("2026-12-31"));
    }

    @Test
    void versionsDoNotMixClassesAndRawJsonDoesNotBecomePublicResponse() throws Exception {
        complete(job);
        long second = queue(); ai.events = List.of(new Event("다른 버전 수업", 2, "14:00", "15:00", null)); complete(second);
        jdbc.update("UPDATE timetables SET parsed_result = '{\"events\":[],\"privatePrompt\":\"secret-file-path\"}'::jsonb WHERE id = ?", timetable);
        own().andExpect(jsonPath("$.events[0].title").value("알고리즘")).andExpect(jsonPath("$.version").value(1));
        String response = request(resource(second), user).andExpect(jsonPath("$.events[0].title").value("다른 버전 수업"))
                .andExpect(jsonPath("$.version").value(2)).andReturn().getResponse().getContentAsString();
        assertThat(response).doesNotContain("privatePrompt", "secret-file-path");
        assertThat(ai.calls.get()).isEqualTo(2);
    }

    @Test
    void foreignMissingAndSpoofedOwnerAreDeniedBeforeLoadingEvents() throws Exception {
        error(request(timetable, other), 404, "RESOURCE_NOT_FOUND");
        error(request(Long.MAX_VALUE, user), 404, "RESOURCE_NOT_FOUND");
        error(mvc.perform(get(path(timetable)).header("Authorization", bearer(other)).header("X-User-Id", user)
                .param("userId", Long.toString(user))), 404, "RESOURCE_NOT_FOUND");
        verify(events, never()).findByTimetableIdAndUserIdOrderByDayOfWeekAscStartTimeAscIdAsc(anyLong(), anyLong());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "01", "+1", "1.0", "abc", "9223372036854775808", "10000000000000000000"})
    void invalidIdsUseCommonBadRequest(String id) throws Exception {
        error(mvc.perform(get("/api/v1/users/me/timetables/" + id).header("Authorization", bearer(user))), 400, "VALIDATION_ERROR");
    }

    @Test
    void anonymousInvalidJwtMissingUserAndWithdrawnUserAreDenied() throws Exception {
        error(mvc.perform(get(path(timetable))), 401, "UNAUTHENTICATED");
        error(mvc.perform(get(path(timetable)).header("Authorization", "Bearer invalid")), 401, "UNAUTHENTICATED");
        error(request(timetable, Long.MAX_VALUE), 401, "UNAUTHENTICATED");
        jdbc.update("UPDATE users SET status = 'WITHDRAWN' WHERE id = ?", user);
        error(own(), 401, "UNAUTHENTICATED");
    }

    @Test
    void absentOriginalFileDoesNotPreventReadingStoredClasses() throws Exception {
        complete(job); storage.objects.clear();
        jdbc.update("UPDATE files SET state = 'REJECTED' WHERE id = ?", Long.parseLong(file));
        own().andExpect(status().isOk()).andExpect(jsonPath("$.events[0].title").value("알고리즘"));
        assertThat(storage.reads.get()).isEqualTo(1);
    }

    @Test
    void databasePreventsClassOwnershipMismatch() {
        complete(job);
        assertThatThrownBy(() -> jdbc.update("UPDATE schedule_events SET user_id = ? WHERE timetable_id = ?", other, timetable))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void eventStorageFailureRollsBackDraftAndJobSuccess() {
        doThrow(new IllegalStateException("private schedule storage failure")).when(events).saveAllAndFlush(any());
        worker.execute(job);
        await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> assertThat(jdbc.queryForObject("SELECT status FROM jobs WHERE id = ?", String.class, job)).isEqualTo("FAILED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM schedule_events WHERE timetable_id = ?", Integer.class, timetable)).isZero();
        assertThat(json.readTree(jdbc.queryForObject("SELECT parsed_result::text FROM timetables WHERE id = ?", String.class, timetable)).get("events").size()).isZero();
    }

    @Test
    void bigTimetableAndEventIdsAreExactStrings() throws Exception {
        long large = 9007199254740993L;
        jdbc.update("""
                INSERT INTO timetables(id, user_id, version, state, created_at, updated_at)
                OVERRIDING SYSTEM VALUE VALUES (?, ?, 999, 'DRAFT', now(), now())
                """, large, user);
        jdbc.update("""
                INSERT INTO schedule_events(id, user_id, timetable_id, kind, title, recurrence,
                    day_of_week, start_time, end_time, timezone, created_at, updated_at)
                OVERRIDING SYSTEM VALUE VALUES (?, ?, ?, 'CLASS', '큰 ID 수업', 'WEEKLY',
                    1, '09:00', '10:00', 'Asia/Seoul', now(), now())
                """, large, user, large);
        request(large, user).andExpect(status().isOk()).andExpect(jsonPath("$.id").value("9007199254740993"))
                .andExpect(jsonPath("$.events[0].id").value("9007199254740993"));
    }

    private long queue() { return Long.parseLong(start.start(user, UUID.randomUUID().toString(), new FileInput(file)).body().jobId()); }
    private long resource(long id) { return jdbc.queryForObject("SELECT resource_id FROM jobs WHERE id = ?", Long.class, id); }
    private void complete(long id) {
        worker.execute(id); await().atMost(Duration.ofSeconds(8)).untilAsserted(() -> assertThat(jdbc.queryForObject("SELECT status FROM jobs WHERE id = ?", String.class, id)).isEqualTo("SUCCEEDED"));
    }
    private String path(long id) { return "/api/v1/users/me/timetables/" + id; }
    private String bearer(long owner) { return "Bearer " + tokens.issue(owner).accessToken(); }
    private ResultActions own() throws Exception { return request(timetable, user); }
    private ResultActions request(long id, long owner) throws Exception { return mvc.perform(get(path(id)).header("Authorization", bearer(owner))); }
    private void error(ResultActions result, int expected, String code) throws Exception {
        result.andExpect(status().is(expected)).andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.requestId").isString()).andExpect(jsonPath("$.fieldErrors").isArray());
    }
}
