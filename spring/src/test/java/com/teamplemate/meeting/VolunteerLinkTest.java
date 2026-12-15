/*
 * 회의에서 자원한 화자가 확정 때 담당 제안으로 이어지는지 확인한다(이슈 #91 통합 테스트에서 드러난 결함).
 * 막으려는 문제: AI가 후보에 준 자원 화자(volunteerSpeakerKey)가 저장·확정에서 버려져
 * "회의에서 자원 -> 담당 제안" 흐름이 끊기는 것, 매핑 안 된(UNMAPPED) 화자나 나간 구성원 때문에 확정 전체가 실패하는 것.
 */
package com.teamplemate.meeting;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.meeting.service.MeetingCreationService;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.task.port.AssigneeCandidatePort.AssigneeProfile;
import com.teamplemate.task.port.FakeAssigneeCandidatePort;
import com.teamplemate.vote.VoteRows;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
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

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class VolunteerLinkTest {

    private static final Instant STARTS = Instant.parse("2026-12-16T01:00:00Z");
    private static final Instant ENDS = Instant.parse("2026-12-16T02:00:00Z");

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
    private FakeAssigneeCandidatePort assignees;

    private MockMvc mvc;
    private long roomId;
    private long owner;
    private long mate;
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
        meetingId = creation.createScheduled(roomId, STARTS, ENDS, List.of(owner, mate));
        clock.setRoomNow(roomId, STARTS);
        clock.setRoomZone(roomId, ZoneId.of("Asia/Seoul"));
        // 담당 제안은 점수 후보(활성 구성원의 프로필)에 든 사람에게만 만들어진다. 나간 구성원은 프로필에 없다
        assignees.clear();
        assignees.setProfiles(roomId, List.of(new AssigneeProfile(owner, Set.of(), 300, false),
                new AssigneeProfile(mate, Set.of(), 300, false)));
        currentMember.signIn(roomId, owner, true);
    }

    @Test
    @DisplayName("MANUAL로 매핑된 자원 화자의 후보는 그 팀원에게 담당 제안이 생기고, 자원 화자 없는 후보는 제안이 없다")
    void mappedVolunteerGetsProposal() throws Exception {
        speaker("SPEAKER_00", mate, "MANUAL");
        minutes(candidate("c1", "\"SPEAKER_00\""), candidate("c2", "null"));

        assertThat(confirm("[\"c1\",\"c2\"]").getStatus()).isEqualTo(200);

        Map<String, Object> c1 = jdbc.queryForMap("select id from tasks where origin_candidate_key = 'c1'");
        Map<String, Object> offer = jdbc.queryForMap(
                "select member_id, status, volunteered from task_assignments where task_id = ?", c1.get("id"));
        assertThat(offer).containsEntry("member_id", mate).containsEntry("status", "PROPOSED")
                .containsEntry("volunteered", true);
        // c2는 자원자가 없어 제안이 생기지 않는다(MINUTES_READY가 담당을 제안하는 대상이다)
        assertThat(count("task_assignments")).isEqualTo(1);
        assertThat(count("agent_runs where trigger_kind = 'MINUTES_READY'")).isEqualTo(1);
    }

    @Test
    @DisplayName("자원 화자가 UNMAPPED이면 담당 제안 없이 할 일만 만들어진다")
    void unmappedVolunteerHasNoProposal() throws Exception {
        speaker("SPEAKER_00", null, "UNMAPPED");
        minutes(candidate("c1", "\"SPEAKER_00\""));

        assertThat(confirm("[\"c1\"]").getStatus()).isEqualTo(200);

        assertThat(count("tasks")).isEqualTo(1);
        assertThat(count("task_assignments")).isZero();
    }

    @Test
    @DisplayName("매핑된 팀원이 나간 구성원이면 확정은 성공하고 그 후보만 제안이 없다")
    void leftMemberIsSkipped() throws Exception {
        long left = VoteRows.member(jdbc, roomId, "퇴장", "LEFT");
        speaker("SPEAKER_00", left, "MANUAL");
        speaker("SPEAKER_01", mate, "MANUAL");
        minutes(candidate("c1", "\"SPEAKER_00\""), candidate("c2", "\"SPEAKER_01\""));

        assertThat(confirm("[\"c1\",\"c2\"]").getStatus()).isEqualTo(200);

        assertThat(count("tasks")).isEqualTo(2);
        assertThat(jdbc.queryForList("select member_id from task_assignments", Long.class)).containsExactly(mate);
    }

    @Test
    @DisplayName("담당 후보 포트를 쓸 수 없으면(운영 기본 구성) 자원 화자가 매핑돼 있어도 확정은 200이고 할 일만 생기며 제안은 0건, MINUTES_READY는 1건이다")
    void unavailablePortConfirmsWithoutProposal() throws Exception {
        assignees.setUnavailable(true);
        speaker("SPEAKER_00", mate, "MANUAL");
        minutes(candidate("c1", "\"SPEAKER_00\""));

        assertThat(confirm("[\"c1\"]").getStatus()).isEqualTo(200);

        assertThat(count("tasks")).isEqualTo(1);
        assertThat(count("task_assignments")).isZero();
        assertThat(count("agent_runs where trigger_kind = 'MINUTES_READY'")).isEqualTo(1);
        // 확정은 롤백되지 않았다(rollback-only 방지가 이 테스트의 목적)
        assertThat(jdbc.queryForObject("select state from meeting_minutes where meeting_id = ?", String.class,
                meetingId)).isEqualTo("CONFIRMED");
    }

    // ---------- 도우미 ----------

    private void speaker(String key, Long memberId, String source) {
        jdbc.update("insert into meeting_speakers (meeting_id, speaker_key, member_id, mapping_source, "
                + "created_at, updated_at) values (?, ?, ?, ?, now(), now())", meetingId, key, memberId, source);
    }

    private static String candidate(String key, String speakerKey) {
        return "{\"candidateKey\":\"" + key + "\",\"existingTaskId\":null,\"title\":\"업무 " + key
                + "\",\"description\":\"\",\"volunteerMemberId\":null,\"volunteerSpeakerKey\":" + speakerKey
                + ",\"dueAt\":null,\"requiredSkills\":[],\"estimatedMinutes\":60,\"stepTexts\":[\"x\"],"
                + "\"rubricItemIds\":[]}";
    }

    private void minutes(String... candidates) {
        jdbc.update("insert into meeting_minutes (meeting_id, summary, task_candidates, state, version, "
                + "created_at, updated_at) values (?, '요약', ?::jsonb, 'DRAFT', 1, now(), now())", meetingId,
                "[" + String.join(",", candidates) + "]");
    }

    private MockHttpServletResponse confirm(String accepted) throws Exception {
        return mvc.perform(put("/api/v1/rooms/" + roomId + "/meetings/" + meetingId + "/minutes/confirmation")
                .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":1,\"acceptedCandidateKeys\":" + accepted + ",\"existingTaskLinks\":[]}"))
                .andReturn().getResponse();
    }

    private int count(String fromAndWhere) {
        return jdbc.queryForObject("select count(*) from " + fromAndWhere, Integer.class);
    }
}
