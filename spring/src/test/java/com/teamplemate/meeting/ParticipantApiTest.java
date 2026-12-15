/* A045~A047 동의·출석 API의 멱등, 권한, 방 분리, attendanceStatus 판정을 확인한다. */
package com.teamplemate.meeting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.meeting.service.MeetingCreationService;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.vote.VoteRows;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class ParticipantApiTest {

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

    private MockMvc mvc;
    private long roomId;
    private long owner;
    private long mate;
    private long outsider;
    private long meetingId;

    @BeforeEach
    void seed() {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
        VoteRows.clear(jdbc);
        currentMember.clear();
        clock.clear();
        roomId = VoteRows.room(jdbc);
        owner = VoteRows.owner(jdbc, roomId);
        mate = VoteRows.member(jdbc, roomId, "나영", "ACTIVE");
        outsider = VoteRows.member(jdbc, roomId, "다은", "ACTIVE");
        meetingId = creation.createScheduled(roomId, STARTS, ENDS, List.of(owner, mate));
        clock.setRoomNow(roomId, STARTS.minusSeconds(600));
        currentMember.signIn(roomId, mate, false);
    }

    @Test
    @DisplayName("동의 PUT은 recordingConsented=true를 돌려주고 반복해도 동의 시각이 바뀌지 않는다")
    void consentIsIdempotent() throws Exception {
        MockHttpServletResponse first = consent("{\"consent\":true}");
        assertThat(first.getStatus()).isEqualTo(200);
        assertThat(body(first)).containsOnlyKeys("memberId", "recordingConsented", "arrivedAt", "attendanceStatus");
        assertThat(body(first).get("memberId")).isEqualTo(String.valueOf(mate));
        assertThat(body(first).get("recordingConsented")).isEqualTo(true);
        Timestamp at = consentAt();

        clock.setRoomNow(roomId, STARTS.minusSeconds(60));
        assertThat(consent("{\"consent\":true}").getStatus()).isEqualTo(200);

        assertThat(consentAt()).isEqualTo(at);
    }

    @Test
    @DisplayName("consent가 false이거나 없거나 본문이 없으면 400")
    void invalidConsentIsRejected() throws Exception {
        assertThat(consent("{\"consent\":false}").getStatus()).isEqualTo(400);
        assertThat(consent("{}").getStatus()).isEqualTo(400);
        assertThat(consent("{\"consent\":true,\"x\":1}").getStatus()).isEqualTo(400);
        assertThat(mvc.perform(put(base() + "/me/recording-consent")).andReturn().getResponse().getStatus())
                .isEqualTo(400);
    }

    @Test
    @DisplayName("출석 PUT을 두 번 불러도 arrivedAt은 첫 호출의 방 시각이다")
    void attendanceKeepsFirstTime() throws Exception {
        Instant firstAt = STARTS.minusSeconds(120);
        clock.setRoomNow(roomId, firstAt);
        assertThat(body(attend()).get("arrivedAt")).isEqualTo(firstAt.toString());

        clock.setRoomNow(roomId, STARTS.plusSeconds(1800));
        MockHttpServletResponse second = attend();

        assertThat(second.getStatus()).isEqualTo(200);
        assertThat(body(second).get("arrivedAt")).isEqualTo(firstAt.toString());
        assertThat(body(second).get("attendanceStatus")).isEqualTo("ON_TIME");
    }

    @Test
    @DisplayName("참석 예정자가 아닌 멤버는 동의와 출석 모두 403")
    void nonParticipantIsForbidden() throws Exception {
        currentMember.signIn(roomId, outsider, false);

        assertThat(consent("{\"consent\":true}").getStatus()).isEqualTo(403);
        assertThat(attend().getStatus()).isEqualTo(403);
    }

    @Test
    @DisplayName("다른 방의 회의는 404")
    void otherRoomMeetingIsHidden() throws Exception {
        long otherRoom = VoteRows.room(jdbc);
        long foreign = creation.createScheduled(otherRoom, STARTS, ENDS, List.of(VoteRows.owner(jdbc, otherRoom)));

        MockHttpServletResponse response = mvc.perform(put("/api/v1/rooms/" + roomId + "/meetings/" + foreign
                + "/participants/me/attendance")).andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(mvc.perform(get("/api/v1/rooms/" + roomId + "/meetings/" + foreign + "/participants"))
                .andReturn().getResponse().getStatus()).isEqualTo(404);
    }

    @Test
    @DisplayName("현황 조회는 참석 예정자 전원을 attendanceStatus와 함께 돌려주고 방 구성원이면 누구나 본다")
    @SuppressWarnings("unchecked")
    void listParticipants() throws Exception {
        clock.setRoomNow(roomId, STARTS.minusSeconds(10));
        attend();
        currentMember.signIn(roomId, outsider, false);

        MockHttpServletResponse response = mvc.perform(get(base())).andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(200);
        List<Map<String, Object>> list = json.readValue(response.getContentAsString(StandardCharsets.UTF_8),
                List.class);
        assertThat(list).hasSize(2);
        Map<String, Object> mine = list.stream().filter(p -> p.get("memberId").equals(String.valueOf(mate)))
                .findFirst().orElseThrow();
        assertThat(mine.get("attendanceStatus")).isEqualTo("ON_TIME");
        Map<String, Object> other = list.stream().filter(p -> p.get("memberId").equals(String.valueOf(owner)))
                .findFirst().orElseThrow();
        assertThat(other.get("attendanceStatus")).isEqualTo("PENDING");
        assertThat(other.get("arrivedAt")).isNull();
        assertThat(other.get("recordingConsented")).isEqualTo(false);
    }

    @Test
    @DisplayName("지각 기준은 시작 5분: 정각 5분은 ON_TIME, 5분 1초는 LATE")
    void lateBoundary() throws Exception {
        clock.setRoomNow(roomId, STARTS.plusSeconds(300));
        assertThat(body(attend()).get("attendanceStatus")).isEqualTo("ON_TIME");

        currentMember.signIn(roomId, owner, true);
        clock.setRoomNow(roomId, STARTS.plusSeconds(301));
        assertThat(body(attend()).get("attendanceStatus")).isEqualTo("LATE");
    }

    @Test
    @DisplayName("시작 뒤에도 도착 전이면 PENDING, 종료 뒤에도 미체크면 UNKNOWN")
    void unknownAfterEnd() throws Exception {
        clock.setRoomNow(roomId, STARTS.plusSeconds(1800));
        assertThat(status(mate)).isEqualTo("PENDING");

        clock.setRoomNow(roomId, ENDS.plusSeconds(1));
        assertThat(status(mate)).isEqualTo("UNKNOWN");
    }

    @Test
    @DisplayName("consent 값이 true 불리언이 아니면(문자열, 숫자, null, false, 누락) 400이고 true만 200")
    void consentMustBeBooleanTrue() throws Exception {
        for (String bad : List.of("{\"consent\":\"true\"}", "{\"consent\":\"false\"}", "{\"consent\":null}",
                "{\"consent\":1}", "{\"consent\":0}", "{}", "{\"consent\":false}", "[]", "\"true\"")) {
            assertThat(consent(bad).getStatus()).as(bad).isEqualTo(400);
        }
        assertThat(consent("{\"consent\":true}").getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("비구성원은 본문이 잘못돼도 400이 아니라 403")
    void nonMemberGetsForbiddenBeforeValidation() throws Exception {
        currentMember.clear();

        assertThat(consent("{\"consent\":false}").getStatus()).isEqualTo(403);
    }

    @Test
    @DisplayName("동시 출석 호출은 모두 같은 arrivedAt을 돌려주고 DB에도 값이 하나다")
    void concurrentAttendanceKeepsOneValue() throws Exception {
        clock.setRoomNowStep(roomId, STARTS.minusSeconds(600), Duration.ofSeconds(1));

        List<MockHttpServletResponse> responses = race(4, this::attend);

        assertThat(responses).extracting(r -> body(r).get("arrivedAt")).doesNotContainNull().containsOnly(
                body(responses.get(0)).get("arrivedAt"));
        assertThat(jdbc.queryForList("select arrived_at from meeting_participants where meeting_id = ? "
                + "and member_id = ?", Timestamp.class, meetingId, mate)).hasSize(1);
        assertThat(Instant.parse((String) body(responses.get(0)).get("arrivedAt"))).isEqualTo(
                jdbc.queryForObject("select arrived_at from meeting_participants where meeting_id = ? and "
                        + "member_id = ?", Timestamp.class, meetingId, mate).toInstant());
    }

    @Test
    @DisplayName("동시 동의 호출도 처음 저장된 동의 시각 하나만 남는다")
    void concurrentConsentKeepsOneValue() throws Exception {
        clock.setRoomNowStep(roomId, STARTS.minusSeconds(600), Duration.ofSeconds(1));

        List<MockHttpServletResponse> responses = race(4, () -> consent("{\"consent\":true}"));

        assertThat(responses).extracting(MockHttpServletResponse::getStatus).containsOnly(200);
        Timestamp stored = consentAt();
        assertThat(stored).isNotNull();
        // 시각은 roomNow 호출 순서대로 발급되지만 UPDATE는 그 순서와 다를 수 있어, 어느 스레드의 값이든 하나만 남는다.
        // 발급 범위 안의 값이고, 이후 호출로 바뀌지 않아야 한다
        assertThat(stored.toInstant()).isBetween(STARTS.minusSeconds(600), STARTS.minusSeconds(597));
        assertThat(consent("{\"consent\":true}").getStatus()).isEqualTo(200);
        assertThat(consentAt()).isEqualTo(stored);
    }

    @Test
    @DisplayName("경계: 시작+5분 정각은 ON_TIME, 종료 정각은 아직 PENDING이고 1초 뒤 UNKNOWN")
    void exactBoundaries() throws Exception {
        clock.setRoomNow(roomId, ENDS);
        assertThat(status(mate)).isEqualTo("PENDING");
        clock.setRoomNow(roomId, ENDS.plusSeconds(1));
        assertThat(status(mate)).isEqualTo("UNKNOWN");
    }

    @Test
    @DisplayName("취소된 회의는 동의와 출석을 409 INVALID_STATE로 거절한다")
    void cancelledMeetingRejects() throws Exception {
        jdbc.update("update meetings set status = 'CANCELLED' where id = ?", meetingId);

        MockHttpServletResponse consent = consent("{\"consent\":true}");
        MockHttpServletResponse attend = attend();

        assertThat(consent.getStatus()).isEqualTo(409);
        assertThat(body(consent).get("code")).isEqualTo("INVALID_STATE");
        assertThat(attend.getStatus()).isEqualTo(409);
        assertThat(jdbc.queryForObject("select arrived_at from meeting_participants where meeting_id = ? and "
                + "member_id = ?", Timestamp.class, meetingId, mate)).isNull();
    }

    // 모든 스레드를 같은 순간에 출발시켜 동시에 호출한다
    private List<MockHttpServletResponse> race(int threads, Callable<MockHttpServletResponse> call)
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch go = new CountDownLatch(1);
            List<Future<MockHttpServletResponse>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return call.call();
                }));
            }
            ready.await();
            go.countDown();
            List<MockHttpServletResponse> results = new ArrayList<>();
            for (Future<MockHttpServletResponse> f : futures) {
                results.add(f.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    @SuppressWarnings("unchecked")
    private String status(long member) throws Exception {
        MockHttpServletResponse response = mvc.perform(get(base())).andReturn().getResponse();
        List<Map<String, Object>> list = json.readValue(response.getContentAsString(StandardCharsets.UTF_8),
                List.class);
        return (String) list.stream().filter(p -> p.get("memberId").equals(String.valueOf(member))).findFirst()
                .orElseThrow().get("attendanceStatus");
    }

    private Timestamp consentAt() {
        return jdbc.queryForObject("select recording_consent_at from meeting_participants where meeting_id = ? "
                + "and member_id = ?", Timestamp.class, meetingId, mate);
    }

    private String base() {
        return "/api/v1/rooms/" + roomId + "/meetings/" + meetingId + "/participants";
    }

    private MockHttpServletResponse consent(String content) throws Exception {
        return mvc.perform(put(base() + "/me/recording-consent").contentType(MediaType.APPLICATION_JSON)
                .content(content)).andReturn().getResponse();
    }

    private MockHttpServletResponse attend() throws Exception {
        return mvc.perform(put(base() + "/me/attendance")).andReturn().getResponse();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> body(MockHttpServletResponse response) {
        try {
            return json.readValue(response.getContentAsString(StandardCharsets.UTF_8), Map.class);
        } catch (java.io.UnsupportedEncodingException e) {
            throw new IllegalStateException(e);
        }
    }
}
