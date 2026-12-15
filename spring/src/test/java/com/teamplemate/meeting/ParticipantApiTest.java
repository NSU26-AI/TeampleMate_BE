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
import java.util.List;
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
    private Map<String, Object> body(MockHttpServletResponse response) throws Exception {
        return json.readValue(response.getContentAsString(StandardCharsets.UTF_8), Map.class);
    }
}
