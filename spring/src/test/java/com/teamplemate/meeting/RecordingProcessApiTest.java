/*
 * A048 녹음 정리 시작 API 검증. 막으려는 잘못:
 *  - 한 명이라도 동의하지 않았는데 녹음이 AI 서버로 나가는 것(PRD F-07)
 *  - 다른 방의 파일이나 녹음이 아닌 파일로 회의를 정리하는 것(존재 여부는 404로 숨긴다)
 *  - 같은 Idempotency-Key 재요청이 작업을 또 만드는 것
 *  - 이미 정리 중이거나 취소된 회의가 다시 시작되는 것
 * 비동기 파이프라인은 Fake AI로 실제로 돌고, 각 테스트는 끝나기 전에 작업이 닫히길 기다려 다음 테스트와 섞이지 않게 한다.
 */
package com.teamplemate.meeting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.file.TestObjectStorage;
import com.teamplemate.meeting.port.FakeAiMeetingClient;
import com.teamplemate.meeting.port.FakeMeetingJobPort;
import com.teamplemate.meeting.service.MeetingCreationService;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.vote.VoteRows;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class, TestObjectStorage.Config.class})
class RecordingProcessApiTest {

    private static final Instant STARTS = Instant.parse("2026-12-16T01:00:00Z");
    private static final Instant ENDS = Instant.parse("2026-12-16T02:00:00Z");

    private final JsonMapper json = new JsonMapper();

    @Autowired
    private WebApplicationContext context;
    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private MeetingCreationService creation;
    @Autowired
    private FakeCurrentMemberPort currentMember;
    @Autowired
    private FakeRoomClockPort clock;
    @Autowired
    private FakeMeetingJobPort jobs;
    @Autowired
    private FakeAiMeetingClient ai;

    private MockMvc mvc;
    private long roomId;
    private long owner;
    private long mate;
    private long mateUserId;
    private long meetingId;
    private long fileId;

    @BeforeEach
    void seed() {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
        VoteRows.clear(jdbc);
        currentMember.clear();
        clock.clear();
        jobs.clear();
        ai.clear();
        roomId = VoteRows.room(jdbc);
        owner = VoteRows.owner(jdbc, roomId);
        mate = VoteRows.member(jdbc, roomId, "나영", "ACTIVE");
        mateUserId = MeetingTestRows.userIdOf(jdbc, mate);
        meetingId = creation.createScheduled(roomId, STARTS, ENDS, List.of(owner, mate));
        MeetingTestRows.consent(jdbc, meetingId, owner);
        MeetingTestRows.consent(jdbc, meetingId, mate);
        fileId = MeetingTestRows.file(jdbc, mateUserId, roomId, "RECORDING");
        clock.setRoomNow(roomId, ENDS.plusSeconds(60));
        currentMember.signIn(roomId, mate, false);
        // 컨트롤러는 작업 요청자(users.id)를 인증 정보(JWT subject)에서 읽는다
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none").subject(String.valueOf(mateUserId)).build();
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
    }

    @AfterEach
    void drain() throws Exception {
        SecurityContextHolder.clearContext();
        // 비동기 파이프라인이 끝난 뒤 다음 테스트가 테이블을 비우도록 기다린다
        long deadline = System.currentTimeMillis() + 10_000;
        while (jobs.all().stream().anyMatch(j -> !j.finished()) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
    }

    @Test
    @DisplayName("전원 동의와 같은 방 RECORDING 파일이면 202와 jobId, QUEUED, pollAfterMs 2000을 돌려주고 회의가 PROCESSING이 된다")
    void acceptsWhenAllConsented() throws Exception {
        MockHttpServletResponse response = start(UUID.randomUUID().toString(), fileId);

        assertThat(response.getStatus()).isEqualTo(202);
        Map<String, Object> body = body(response);
        assertThat(body).containsOnlyKeys("jobId", "status", "pollAfterMs");
        assertThat(body.get("status")).isEqualTo("QUEUED");
        assertThat(body.get("pollAfterMs")).isEqualTo(2000);
        assertThat(jobs.all()).hasSize(1);
        FakeMeetingJobPort.Job job = jobs.all().getFirst();
        assertThat(body.get("jobId")).isEqualTo(String.valueOf(job.id));
        // 작업 요청자는 방 구성원 ID가 아니라 사용자 ID다
        assertThat(job.ownerUserId).isEqualTo(mateUserId);
        assertThat(job.meetingId).isEqualTo(meetingId);
        assertThat(jdbc.queryForObject("select recording_file_id from meetings where id = ?", Long.class, meetingId))
                .isEqualTo(fileId);
        assertThat(com.teamplemate.room.entity.Room.Phase.valueOf(
                jdbc.queryForObject("select phase from rooms where id = ?", String.class, roomId)).ordinal())
                .isGreaterThanOrEqualTo(com.teamplemate.room.entity.Room.Phase.PROCESSING.ordinal());
    }

    @Test
    @DisplayName("한 명이라도 녹음 동의가 없으면 409 INVALID_STATE이고 작업을 만들지 않는다")
    void rejectsWhenSomeoneNotConsented() throws Exception {
        jdbc.update("update meeting_participants set recording_consent_at = null where meeting_id = ? and member_id = ?",
                meetingId, owner);

        MockHttpServletResponse response = start(UUID.randomUUID().toString(), fileId);

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(body(response).get("code")).isEqualTo("INVALID_STATE");
        assertThat(jobs.all()).isEmpty();
        assertThat(meetingStatus()).isEqualTo("SCHEDULED");
    }

    @Test
    @DisplayName("다른 방의 파일, 녹음이 아닌 파일, 없는 파일은 모두 404로 존재를 숨긴다")
    void hidesForeignOrWrongKindOrMissingFile() throws Exception {
        long otherRoom = VoteRows.room(jdbc);
        long foreignUser = MeetingTestRows.userIdOf(jdbc, VoteRows.owner(jdbc, otherRoom));
        long foreign = MeetingTestRows.file(jdbc, foreignUser, otherRoom, "RECORDING");
        long wrongKind = MeetingTestRows.file(jdbc, mateUserId, roomId, "ASSIGNMENT");

        for (long id : new long[] {foreign, wrongKind, 999_999L}) {
            MockHttpServletResponse response = start(UUID.randomUUID().toString(), id);
            assertThat(response.getStatus()).isEqualTo(404);
        }
        assertThat(jobs.all()).isEmpty();
        assertThat(meetingStatus()).isEqualTo("SCHEDULED");
    }

    @Test
    @DisplayName("다른 방의 회의는 404")
    void hidesForeignMeeting() throws Exception {
        long otherRoom = VoteRows.room(jdbc);
        long foreign = creation.createScheduled(otherRoom, STARTS, ENDS, List.of(VoteRows.owner(jdbc, otherRoom)));

        MockHttpServletResponse response = mvc.perform(post(url(foreign))
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).content(request(fileId))).andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(404);
    }

    @Test
    @DisplayName("Idempotency-Key가 없으면 400")
    void requiresIdempotencyKey() throws Exception {
        MockHttpServletResponse response = mvc.perform(post(url(meetingId))
                .contentType(MediaType.APPLICATION_JSON).content(request(fileId))).andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(jobs.all()).isEmpty();
    }

    @Test
    @DisplayName("본문이 FileInput이 아니면(fileId 없음, 숫자 아님, 모르는 필드) 400")
    void rejectsInvalidBody() throws Exception {
        for (String bad : new String[] {"{}", "{\"fileId\":\"abc\"}", "{\"fileId\":\"" + fileId + "\",\"x\":1}"}) {
            MockHttpServletResponse response = mvc.perform(post(url(meetingId))
                    .header("Idempotency-Key", UUID.randomUUID().toString())
                    .contentType(MediaType.APPLICATION_JSON).content(bad)).andReturn().getResponse();
            assertThat(response.getStatus()).as(bad).isEqualTo(400);
        }
    }

    @Test
    @DisplayName("같은 키와 같은 본문을 다시 보내면 같은 jobId를 돌려주고 작업을 하나만 만든다")
    void sameKeyReplaysSameJob() throws Exception {
        String key = UUID.randomUUID().toString();
        MockHttpServletResponse first = start(key, fileId);
        MockHttpServletResponse second = start(key, fileId);

        assertThat(first.getStatus()).isEqualTo(202);
        assertThat(second.getStatus()).isEqualTo(202);
        assertThat(body(second).get("jobId")).isEqualTo(body(first).get("jobId"));
        assertThat(jobs.all()).hasSize(1);
    }

    @Test
    @DisplayName("같은 키에 다른 본문을 보내면 409 IDEMPOTENCY_KEY_REUSED")
    void sameKeyDifferentBodyConflicts() throws Exception {
        String key = UUID.randomUUID().toString();
        long another = MeetingTestRows.file(jdbc, mateUserId, roomId, "RECORDING");
        assertThat(start(key, fileId).getStatus()).isEqualTo(202);

        MockHttpServletResponse second = start(key, another);

        assertThat(second.getStatus()).isEqualTo(409);
        assertThat(body(second).get("code")).isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    @DisplayName("취소된 회의와 이미 정리 중인 회의, 정리가 끝난 회의는 409 INVALID_STATE")
    void rejectsNonScheduledMeeting() throws Exception {
        for (String status : new String[] {"CANCELLED", "PROCESSING", "COMPLETED"}) {
            jdbc.update("update meetings set status = ? where id = ?", status, meetingId);

            MockHttpServletResponse response = start(UUID.randomUUID().toString(), fileId);

            assertThat(response.getStatus()).as(status).isEqualTo(409);
            assertThat(body(response).get("code")).as(status).isEqualTo("INVALID_STATE");
        }
        assertThat(jobs.all()).isEmpty();
    }

    @Test
    @DisplayName("이미 회의록(수동 입력 포함)이 있는 회의는 409 INVALID_STATE이고 AI 작업을 만들지 않는다(AI 비용 낭비 방지)")
    void rejectsWhenMinutesAlreadyExist() throws Exception {
        jdbc.update("insert into meeting_minutes (meeting_id, summary, task_candidates, state, version, "
                + "created_at, updated_at) values (?, '직접 쓴 요약', '[]'::jsonb, 'DRAFT', 1, now(), now())", meetingId);

        MockHttpServletResponse response = start(UUID.randomUUID().toString(), fileId);

        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(body(response).get("code")).isEqualTo("INVALID_STATE");
        assertThat(jobs.all()).isEmpty();
        assertThat(meetingStatus()).isEqualTo("SCHEDULED");
    }

    @Test
    @DisplayName("방 구성원이 아니면 403이고 어떤 검증도 하지 않는다")
    void nonMemberIsForbidden() throws Exception {
        currentMember.clear();

        MockHttpServletResponse response = start(UUID.randomUUID().toString(), fileId);

        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(jobs.all()).isEmpty();
    }

    private MockHttpServletResponse start(String key, long file) throws Exception {
        return mvc.perform(post(url(meetingId)).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content(request(file))).andReturn().getResponse();
    }

    private String url(long meeting) {
        return "/api/v1/rooms/" + roomId + "/meetings/" + meeting + "/recording-processes";
    }

    private static String request(long file) {
        return "{\"fileId\":\"" + file + "\"}";
    }

    private String meetingStatus() {
        return jdbc.queryForObject("select status from meetings where id = ?", String.class, meetingId);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> body(MockHttpServletResponse response) throws Exception {
        return json.readValue(response.getContentAsString(), Map.class);
    }
}
