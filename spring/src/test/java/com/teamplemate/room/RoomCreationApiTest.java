package com.teamplemate.room;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.room.entity.RoomMember;
import com.teamplemate.room.repository.RoomMemberRepository;
import com.teamplemate.room.repository.RoomRepository;
import com.teamplemate.shared.idempotency.IdempotencyService;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.user.service.UserService;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@AutoConfigureMockMvc
@Import(PostgresTestConfig.class)
class RoomCreationApiTest {
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired IdempotencyService idempotency;
    @Autowired EntityManager entities;
    @MockitoSpyBean RoomMemberRepository members;
    @MockitoSpyBean RoomRepository rooms;
    private long userId;
    private String token;

    @BeforeEach
    void setup() {
        userId = users.signIn("room-test-" + UUID.randomUUID(), "전역이름");
        token = tokens.issue(userId).accessToken();
    }

    @Test
    void createsRoomOwnerConsentAndContractResponseTogether() throws Exception {
        Instant before = Instant.now();
        var response = send("key", input()).andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").isString())
                .andExpect(jsonPath("$.name").value("새 프로젝트"))
                .andExpect(jsonPath("$.timezone").value("Asia/Seoul"))
                .andExpect(jsonPath("$.phase").value("PLANNING"))
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.progressPercent").value(0))
                .andExpect(jsonPath("$.nextMeetingId").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.nextMilestoneId").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.complaintBatchTime").value("21:00"))
                .andExpect(jsonPath("$.isDemo").value(false))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse();
        JsonNode body = json.readTree(response.getContentAsString());
        assertThat(body.size()).isEqualTo(11);
        long roomId = Long.parseLong(body.get("id").asString());
        Map<String, Object> member = jdbc.queryForMap("""
                SELECT m.*, r.owner_member_id FROM room_members m JOIN rooms r ON r.id = m.room_id
                WHERE r.id = ?
                """, roomId);
        assertThat(member.get("id")).isEqualTo(member.get("owner_member_id"));
        assertThat(member.get("user_id")).isEqualTo(userId);
        assertThat(member.get("nickname")).isEqualTo("방장별명");
        assertThat(member.get("role")).isEqualTo("OWNER");
        assertThat(member.get("status")).isEqualTo("ACTIVE");
        assertThat(member.get("schedule_consent_at")).isEqualTo(member.get("contribution_notice_at"))
                .isEqualTo(member.get("joined_at"));
        Instant consent = ((java.sql.Timestamp) member.get("schedule_consent_at")).toInstant();
        assertThat(consent).isBetween(before.minusMillis(1), Instant.now());
        assertThat(jdbc.queryForObject("SELECT deadline_at FROM rooms WHERE id = ?", java.sql.Timestamp.class, roomId)
                .toInstant()).isEqualTo(Instant.parse(body.get("deadlineAt").asString()));
        assertThat(users.profile(userId).nickname()).isEqualTo("전역이름");
        assertThat(recordCount()).isEqualTo(1);
    }

    @Test
    void omittedTimezoneDefaultsToSeoul() throws Exception {
        var body = input();
        body.remove("timezone");
        send("key", body).andExpect(status().isCreated()).andExpect(jsonPath("$.timezone").value("Asia/Seoul"));
    }

    @Test
    void explicitTimezoneAndOffsetArePreservedAsUtcInstant() throws Exception {
        var body = input();
        body.put("timezone", "America/New_York");
        body.put("deadlineAt", "2027-01-01T12:30:00-05:00");
        send("key", body).andExpect(status().isCreated())
                .andExpect(jsonPath("$.timezone").value("America/New_York"))
                .andExpect(jsonPath("$.deadlineAt").value("2027-01-01T17:30:00Z"));
    }

    @Test
    void replayReturnsOriginalResponseWithoutDuplicateRoomAndGetsNewRequestId() throws Exception {
        var body = input();
        var first = send("same", body).andExpect(status().isCreated()).andReturn().getResponse();
        var replay = send("same", body).andExpect(status().isCreated()).andReturn().getResponse();
        assertThat(json.readTree(replay.getContentAsString())).isEqualTo(json.readTree(first.getContentAsString()));
        assertThat(replay.getHeader("X-Request-Id")).isNotEqualTo(first.getHeader("X-Request-Id"));
        assertThat(roomCount()).isEqualTo(1);
        assertThat(recordCount()).isEqualTo(1);
        verify(members, times(1)).saveAndFlush(any(RoomMember.class));
    }

    @Test
    void sameKeyWithAnotherBodyIsCommon409() throws Exception {
        var body = input();
        send("same", body).andExpect(status().isCreated());
        body.put("name", "다른 프로젝트");
        error(send("same", body), 409, "IDEMPOTENCY_KEY_REUSED");
        assertThat(roomCount()).isEqualTo(1);
    }

    @Test
    void anotherUserCanUseSameKeyWithoutReceivingFirstUsersRoom() throws Exception {
        var body = input();
        String firstId = json.readTree(send("same", body).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString()).get("id").asString();
        long other = users.signIn("room-other-" + UUID.randomUUID(), "다른사람");
        var response = mvc.perform(post("/api/v1/rooms").header("Authorization", "Bearer " + tokens.issue(other).accessToken())
                .header("Idempotency-Key", "same").contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andExpect(status().isCreated()).andReturn().getResponse();
        assertThat(json.readTree(response.getContentAsString()).get("id").asString()).isNotEqualTo(firstId);
    }

    @Test
    void simultaneousRequestIs409AndLaterReplayCreatesOnlyOneRoom() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            started.countDown();
            if (!release.await(15, TimeUnit.SECONDS)) throw new AssertionError("동시 요청 해제 시간 초과");
            RoomMember owner = call.getArgument(0);
            entities.persist(owner);
            entities.flush();
            return owner;
        }).when(members).saveAndFlush(any(RoomMember.class));
        var body = input();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> send("same", body).andReturn().getResponse());
            try {
                assertThat(started.await(15, TimeUnit.SECONDS)).isTrue();
                var duplicate = pool.submit(() -> {
                    error(send("same", body), 409, "REQUEST_IN_PROGRESS");
                    return true;
                });
                assertThat(duplicate.get(5, TimeUnit.SECONDS)).isTrue();
                assertThat(roomCount()).isZero();
            } finally {
                release.countDown();
            }
            assertThat(first.get(10, TimeUnit.SECONDS).getStatus()).isEqualTo(201);
        }
        send("same", body).andExpect(status().isCreated());
        assertThat(roomCount()).isEqualTo(1);
    }

    @Test
    void memberSaveFailureRollsBackRoomAndIdempotencyRecordAndAllowsRetry() throws Exception {
        int before = totalRooms();
        doThrow(new DataIntegrityViolationException("private database detail"))
                .when(members).saveAndFlush(any(RoomMember.class));
        var body = input();
        error(send("key", body), 500, "INTERNAL_ERROR")
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("private database detail"))));
        assertThat(roomCount()).isZero();
        assertThat(totalRooms()).isEqualTo(before);
        assertThat(recordCount()).isZero();
        reset(members);
        send("key", body).andExpect(status().isCreated());
        assertThat(roomCount()).isEqualTo(1);
    }

    @Test
    void commitFailureRollsBackRoomMemberAndStoredResponse() throws Exception {
        int before = totalRooms();
        // 성공한 것처럼 응답을 만들더라도 방장 FK가 없으면 지연 제약이 COMMIT을 막는다.
        doReturn(1).when(rooms).initializeOwner(anyLong(), anyLong());
        error(send("key", input()), 500, "INTERNAL_ERROR");
        assertThat(roomCount()).isZero();
        assertThat(totalRooms()).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM room_members WHERE user_id = ?", Integer.class, userId)).isZero();
        assertThat(recordCount()).isZero();
    }

    @Test
    void authenticationIsRequiredAndWithdrawnUserCannotReadStoredResponse() throws Exception {
        var body = input();
        error(mvc.perform(post("/api/v1/rooms").contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", "key").content(json.writeValueAsString(body))), 401, "UNAUTHENTICATED");
        send("key", body).andExpect(status().isCreated());
        jdbc.update("UPDATE users SET status = 'WITHDRAWN' WHERE id = ?", userId);
        error(send("key", body), 401, "UNAUTHENTICATED");
        assertThat(roomCount()).isEqualTo(1);
    }

    @Test
    void tokenForMissingUserCannotCreate() throws Exception {
        token = tokens.issue(Long.MAX_VALUE).accessToken();
        error(send("key", input()), 401, "UNAUTHENTICATED");
        assertThat(roomCount()).isZero();
    }

    @Test
    void missingAndInvalidIdempotencyKeysAre400() throws Exception {
        for (String key : new String[] {null, "", " ", "x".repeat(101)}) {
            error(send(key, input()), 400, "VALIDATION_ERROR");
        }
        assertThat(roomCount()).isZero();
        assertThat(recordCount()).isZero();
    }

    @Test
    void unknownFieldsAndWrongJsonTypesAreRejected() throws Exception {
        for (String body : new String[] {
                "{", "[]", "null",
                json.writeValueAsString(with("ownerMemberId", "123")),
                json.writeValueAsString(with("shareSchedule", "true")),
                json.writeValueAsString(with("acceptContributionNotice", 1)),
                json.writeValueAsString(with("name", 123)),
                json.writeValueAsString(with("nickname", 123)),
                json.writeValueAsString(with("deadlineAt", 1799900000)),
                json.writeValueAsString(with("timezone", 9))}) {
            error(mvc.perform(post("/api/v1/rooms").header("Authorization", "Bearer " + token)
                    .header("Idempotency-Key", "key").contentType(MediaType.APPLICATION_JSON).content(body)),
                    400, "VALIDATION_ERROR");
        }
        assertThat(roomCount()).isZero();
    }

    @Test
    void unsupportedContentTypeDoesNotBecomeServerError() throws Exception {
        error(mvc.perform(post("/api/v1/rooms").header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", "key").contentType(MediaType.TEXT_PLAIN)
                .content(json.writeValueAsString(input()))), 415, "VALIDATION_ERROR");
        assertThat(roomCount()).isZero();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidFields")
    void invalidFieldsDoNotCreateAnything(String name, String field, Object value) throws Exception {
        error(send("key", with(field, value)), 400, "VALIDATION_ERROR");
        assertThat(roomCount()).isZero();
        assertThat(recordCount()).isZero();
    }

    static Stream<Arguments> invalidFields() {
        return Stream.of(
                Arguments.of("방 이름 누락", "name", null),
                Arguments.of("빈 방 이름", "name", " "),
                Arguments.of("긴 방 이름", "name", "가".repeat(101)),
                Arguments.of("닉네임 누락", "nickname", null),
                Arguments.of("짧은 닉네임", "nickname", "가"),
                Arguments.of("긴 닉네임", "nickname", "가".repeat(11)),
                Arguments.of("제어 문자", "nickname", "가\n나"),
                Arguments.of("마감 누락", "deadlineAt", null),
                Arguments.of("지난 마감", "deadlineAt", "2000-01-01T00:00:00Z"),
                Arguments.of("offset 누락", "deadlineAt", "2027-01-01T00:00:00"),
                Arguments.of("잘못된 timezone", "timezone", "Not/A_Zone"),
                Arguments.of("null timezone", "timezone", null),
                Arguments.of("공백 timezone", "timezone", " "),
                Arguments.of("공유 동의 누락", "shareSchedule", null),
                Arguments.of("공유 동의 거부", "shareSchedule", false),
                Arguments.of("기여 안내 누락", "acceptContributionNotice", null),
                Arguments.of("기여 안내 거부", "acceptContributionNotice", false));
    }

    @Test
    void unicodeNicknameLengthUsesCodePoints() throws Exception {
        send("key", with("nickname", "😀".repeat(10))).andExpect(status().isCreated());
    }

    private Map<String, Object> input() {
        var input = new LinkedHashMap<String, Object>();
        input.put("name", "새 프로젝트");
        input.put("deadlineAt", "2027-01-01T21:00:00+09:00");
        input.put("timezone", "Asia/Seoul");
        input.put("nickname", "방장별명");
        input.put("shareSchedule", true);
        input.put("acceptContributionNotice", true);
        return input;
    }

    private Map<String, Object> with(String field, Object value) {
        var body = input();
        body.put(field, value);
        return body;
    }

    private ResultActions send(String key, Map<String, Object> body) throws Exception {
        var request = post("/api/v1/rooms").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        if (key != null) request.header("Idempotency-Key", key);
        return mvc.perform(request);
    }

    private ResultActions error(ResultActions result, int status, String code) throws Exception {
        var response = result.andExpect(status().is(status)).andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.requestId").isNotEmpty()).andExpect(jsonPath("$.fieldErrors").isArray());
        var http = response.andReturn().getResponse();
        assertThat(json.readTree(http.getContentAsString()).get("requestId").asString()).isEqualTo(http.getHeader("X-Request-Id"));
        return response;
    }

    private int roomCount() {
        return jdbc.queryForObject("SELECT count(*) FROM room_members WHERE user_id = ?", Integer.class, userId);
    }

    private int totalRooms() {
        return jdbc.queryForObject("SELECT count(*) FROM rooms", Integer.class);
    }

    private int recordCount() {
        return jdbc.queryForObject("SELECT count(*) FROM idempotency_records WHERE scope = ?", Integer.class,
                idempotency.scope("user:" + userId, "POST", "/api/v1/rooms"));
    }
}
