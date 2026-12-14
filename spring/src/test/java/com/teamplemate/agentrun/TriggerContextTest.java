/*
 * 트리거 문맥 제공자(TriggerContextProvider)와 claim의 문맥 채우기 수용 기준을 고정하는 통합 테스트(이슈 #34 작업 7).
 * 대상: AgentRunService.claim(RunLaunch.context), ReplyContextProvider(conversation), RejectedAssignmentContextProvider(task).
 * 기준: task-7-brief, CLAUDE.md 7절(고충 원문은 에이전트 컨텍스트에 들어가지 않는다).
 *
 * 정한 데이터 연결(결정 근거는 보고서에 있다):
 *   - REPLY 키 = 답장 메시지 ID. replyText = 그 메시지 본문, memberId = 답장을 보낸 팀원(senderMemberId).
 *   - taskId = followups.reply_message_id가 그 메시지를 가리키는 팔로업 행의 task_id. 팔로업 연결이 없으면 taskId는 생략한다.
 *   - ASSIGNMENT_REJECTED 키 = 담당 제안 ID. {taskId, memberId(거절한 사람)}.
 *   - 지원 제공자가 없는 트리거(HOURLY 등)나, 제공자가 문맥을 만들 수 없는 키(없는 ID, 다른 방, PRIVATE 메시지)는 빈 맵이다.
 *
 * 막으려는 것: 1:1(PRIVATE) 메시지의 고충 원문이 키 하나만 바꿔 넣는 방식으로 AI 문맥에 흘러가는 일.
 */
package com.teamplemate.agentrun;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.agentrun.service.RunLaunch;
import com.teamplemate.agentrun.service.TriggerContextProvider;
import com.teamplemate.agentrun.service.TriggerType;
import com.teamplemate.conversation.service.ReplyContextProvider;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.task.port.AssigneeCandidatePort.AssigneeProfile;
import com.teamplemate.task.port.FakeAssigneeCandidatePort;
import com.teamplemate.task.service.RejectedAssignmentContextProvider;
import com.teamplemate.task.service.TaskAssignmentService;
import com.teamplemate.task.service.TaskCreationService;
import com.teamplemate.task.service.TaskCreationService.NewTaskCommand;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class TriggerContextTest {

    private static final long ROOM = 1L;
    private static final long OTHER_ROOM = 2L;
    private static final long ME = 10L;
    private static final long MATE = 11L;
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");
    private static final Instant DUE = Instant.parse("2026-12-15T00:00:00Z");
    private static final String SECRET = "특정 팀원이 무임승차해서 너무 힘들어요(고충 원문)";

    private final JdbcTemplate jdbc;
    private final AgentRunService runs;
    private final TaskCreationService creation;
    private final TaskAssignmentService assignments;
    private final FakeRoomClockPort clock;
    private final FakeAssigneeCandidatePort candidates;
    private final ReplyContextProvider replyProvider;
    private final RejectedAssignmentContextProvider rejectedProvider;

    @Autowired
    TriggerContextTest(JdbcTemplate jdbc, AgentRunService runs, TaskCreationService creation,
            TaskAssignmentService assignments, FakeRoomClockPort clock, FakeAssigneeCandidatePort candidates,
            ReplyContextProvider replyProvider, RejectedAssignmentContextProvider rejectedProvider) {
        this.jdbc = jdbc;
        this.runs = runs;
        this.creation = creation;
        this.assignments = assignments;
        this.clock = clock;
        this.candidates = candidates;
        this.replyProvider = replyProvider;
        this.rejectedProvider = rejectedProvider;
    }

    @BeforeEach
    void reset() {
        jdbc.execute("truncate table followups, messages, agent_steps, agent_runs, task_rubric_links, "
                + "task_events, task_steps, task_assignments, tasks restart identity cascade");
        clock.clear();
        candidates.clear();
        for (long roomId : new long[] {ROOM, OTHER_ROOM}) {
            clock.setRoomNow(roomId, NOW);
            clock.setRoomZone(roomId, ZoneId.of("Asia/Seoul"));
            candidates.setProfiles(roomId, List.of(
                    new AssigneeProfile(ME, Set.of(), 300, false),
                    new AssigneeProfile(MATE, Set.of(), 300, false)));
        }
    }

    // ---------------------------------------------------------------------------
    // 제공자 지원 범위
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("ReplyContextProvider는 REPLY만, RejectedAssignmentContextProvider는 ASSIGNMENT_REJECTED만 지원한다")
    void providersSupportOnlyTheirTrigger() {
        for (TriggerType type : TriggerType.values()) {
            assertThat(replyProvider.supports(type)).isEqualTo(type == TriggerType.REPLY);
            assertThat(rejectedProvider.supports(type)).isEqualTo(type == TriggerType.ASSIGNMENT_REJECTED);
        }
    }

    // ---------------------------------------------------------------------------
    // REPLY
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("REPLY 문맥에 답장 글과 할 일 ID가 있다: 키는 replyMessageId, replyText, taskId, memberId뿐이다")
    void replyContextHasReplyTextAndTaskId() {
        long taskId = task();
        long question = insertMessage(ROOM, "TEAM", null, null, "FOLLOWUP", "어디까지 됐나요?");
        long reply = insertMessage(ROOM, "TEAM", null, MATE, "CHAT", "거의 다 했어요");
        jdbc.update("update messages set reply_to_id = ? where id = ?", question, reply);
        insertFollowup(MATE, taskId, question, reply);

        Map<String, String> context = replyProvider.contextFor(ROOM, String.valueOf(reply));

        assertThat(context).containsOnlyKeys("replyMessageId", "replyText", "taskId", "memberId");
        assertThat(context).containsEntry("replyMessageId", String.valueOf(reply))
                .containsEntry("replyText", "거의 다 했어요")
                .containsEntry("taskId", String.valueOf(taskId))
                .containsEntry("memberId", String.valueOf(MATE));
    }

    @Test
    @DisplayName("팔로업과 연결되지 않은 팀 답장은 taskId를 생략하고 나머지 허용 키만 채운다")
    void replyWithoutFollowupOmitsTaskId() {
        long reply = insertMessage(ROOM, "TEAM", null, MATE, "CHAT", "점심 먹고 할게요");

        Map<String, String> context = replyProvider.contextFor(ROOM, String.valueOf(reply));

        assertThat(context).containsOnlyKeys("replyMessageId", "replyText", "memberId");
        assertThat(context).containsEntry("replyText", "점심 먹고 할게요");
    }

    @Test
    @DisplayName("고충 관련 PRIVATE 메시지 ID로는 문맥이 비어 있다(원문이 context에 들어가지 않는다)")
    void privateMessageYieldsEmptyContext() {
        long privateMessage = insertMessage(ROOM, "PRIVATE", MATE, MATE, "CHAT", SECRET);

        Map<String, String> context = replyProvider.contextFor(ROOM, String.valueOf(privateMessage));

        assertThat(context).isEmpty();
    }

    @Test
    @DisplayName("팔로업 답장 칸이 PRIVATE 메시지를 가리키게 만들어도 문맥은 비어 있고 원문은 어떤 값에도 없다")
    void privateMessageLinkedToFollowupStillEmpty() {
        long taskId = task();
        long question = insertMessage(ROOM, "TEAM", null, null, "FOLLOWUP", "어디까지 됐나요?");
        long privateMessage = insertMessage(ROOM, "PRIVATE", MATE, MATE, "CHAT", SECRET);
        insertFollowup(MATE, taskId, question, privateMessage);

        Map<String, String> context = replyProvider.contextFor(ROOM, String.valueOf(privateMessage));

        assertThat(context).isEmpty();
        assertThat(context.values()).noneMatch(value -> value.contains("고충"));
    }

    @Test
    @DisplayName("없는 메시지 ID, 숫자가 아닌 키, 다른 방의 메시지는 빈 문맥이다")
    void unknownOrForeignKeyYieldsEmptyContext() {
        long reply = insertMessage(ROOM, "TEAM", null, MATE, "CHAT", "다른 방의 답장");

        assertThat(replyProvider.contextFor(ROOM, "999999")).isEmpty();
        assertThat(replyProvider.contextFor(ROOM, "not-a-number")).isEmpty();
        // URL의 방과 자원의 방이 다르면 존재 여부도 알려 주지 않는다
        assertThat(replyProvider.contextFor(OTHER_ROOM, String.valueOf(reply))).isEmpty();
    }

    // ---------------------------------------------------------------------------
    // ASSIGNMENT_REJECTED
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("ASSIGNMENT_REJECTED 문맥은 {taskId, memberId(거절한 사람)}뿐이다")
    void rejectedContextHasTaskAndMember() {
        long taskId = task();
        assignments.proposeDirect(ROOM, taskId, MATE, "테스트 준비", false);
        long offerId = offerOf(taskId);

        Map<String, String> context = rejectedProvider.contextFor(ROOM, String.valueOf(offerId));

        assertThat(context).containsOnlyKeys("taskId", "memberId");
        assertThat(context).containsEntry("taskId", String.valueOf(taskId))
                .containsEntry("memberId", String.valueOf(MATE));
    }

    @Test
    @DisplayName("다른 방의 담당 제안 ID나 없는 ID, 숫자가 아닌 키는 빈 문맥이다")
    void rejectedForeignOrUnknownKeyYieldsEmptyContext() {
        long taskId = task();
        assignments.proposeDirect(ROOM, taskId, MATE, "테스트 준비", false);
        long offerId = offerOf(taskId);

        assertThat(rejectedProvider.contextFor(OTHER_ROOM, String.valueOf(offerId))).isEmpty();
        assertThat(rejectedProvider.contextFor(ROOM, "999999")).isEmpty();
        assertThat(rejectedProvider.contextFor(ROOM, "not-a-number")).isEmpty();
    }

    // ---------------------------------------------------------------------------
    // claim: 제공자 목록에서 맞는 것을 찾아 RunLaunch.context를 채운다
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("claim이 REPLY 실행의 context를 ReplyContextProvider 결과로 채운다")
    void claimFillsReplyContext() {
        long taskId = task();
        long question = insertMessage(ROOM, "TEAM", null, null, "FOLLOWUP", "어디까지 됐나요?");
        long reply = insertMessage(ROOM, "TEAM", null, MATE, "CHAT", "거의 다 했어요");
        insertFollowup(MATE, taskId, question, reply);
        long runId = runs.start(ROOM, TriggerType.REPLY, String.valueOf(reply));

        RunLaunch launch = runs.claim(runId).orElseThrow();

        assertThat(launch.context()).containsOnlyKeys("replyMessageId", "replyText", "taskId", "memberId", "nowAt");
        assertThat(launch.context()).containsEntry("replyText", "거의 다 했어요")
                .containsEntry("taskId", String.valueOf(taskId));
    }

    @Test
    @DisplayName("claim이 ASSIGNMENT_REJECTED 실행의 context를 {taskId, memberId}로 채운다")
    void claimFillsRejectedContext() {
        long taskId = task();
        assignments.proposeDirect(ROOM, taskId, MATE, "테스트 준비", false);
        long offerId = offerOf(taskId);
        long runId = runs.start(ROOM, TriggerType.ASSIGNMENT_REJECTED, String.valueOf(offerId));

        RunLaunch launch = runs.claim(runId).orElseThrow();

        assertThat(launch.context()).containsOnlyKeys("taskId", "memberId", "nowAt");
        assertThat(launch.context()).containsEntry("taskId", String.valueOf(taskId))
                .containsEntry("memberId", String.valueOf(MATE));
    }

    @Test
    @DisplayName("지원하는 제공자가 없는 트리거(HOURLY)는 claim의 context는 nowAt뿐이다")
    void claimWithoutProviderGivesEmptyContext() {
        long runId = runs.start(ROOM, TriggerType.HOURLY, "2026-12-14T00:00:00Z");

        RunLaunch launch = runs.claim(runId).orElseThrow();

        // 제공자가 만들 문맥이 없어도 서버 현재 시각(nowAt)은 항상 들어간다
        assertThat(launch.context()).containsOnlyKeys("nowAt");
    }

    @Test
    @DisplayName("PRIVATE 메시지 ID를 키로 가진 REPLY 실행도 claim의 context는 nowAt뿐이다(고충 원문 차단)")
    void claimWithPrivateMessageKeyGivesEmptyContext() {
        long privateMessage = insertMessage(ROOM, "PRIVATE", MATE, MATE, "CHAT", SECRET);
        long runId = runs.start(ROOM, TriggerType.REPLY, String.valueOf(privateMessage));

        RunLaunch launch = runs.claim(runId).orElseThrow();

        // 제공자가 만들 문맥이 없어도 서버 현재 시각(nowAt)은 항상 들어간다
        assertThat(launch.context()).containsOnlyKeys("nowAt");
    }

    // 모든 제공자 구현이 같은 계약을 따르는지 보는 데 쓰는 타입 확인(컴파일 시점에 인터페이스를 고정한다)
    @Test
    @DisplayName("두 제공자는 TriggerContextProvider 인터페이스를 구현한다")
    void providersImplementInterface() {
        assertThat(List.<TriggerContextProvider>of(replyProvider, rejectedProvider)).hasSize(2);
    }

    // ---------------------------------------------------------------------------
    // 준비 도우미
    // ---------------------------------------------------------------------------

    private long task() {
        return creation.createManual(ROOM, ME, new NewTaskCommand("발표 자료 만들기", null, DUE, null,
                List.of(), 90, List.of("초안", "검토", "정리"), List.of(), null));
    }

    private long offerOf(long taskId) {
        return jdbc.queryForObject("select id from task_assignments where task_id = ?", Long.class, taskId);
    }

    // 메시지를 SQL로 직접 넣는다(ReplyApiTest와 같은 방식). 순번은 방의 다음 번호를 쓴다
    private long insertMessage(long roomId, String visibility, Long privateMemberId, Long senderMemberId,
            String kind, String body) {
        String senderKind = senderMemberId == null ? "AGENT" : "MEMBER";
        return jdbc.queryForObject("insert into messages (room_id, visibility, private_member_id, "
                        + "sender_member_id, sender_kind, kind, body, sequence, created_at, updated_at) "
                        + "values (?, ?, ?, ?, ?, ?, ?, "
                        + "(select coalesce(max(sequence), 0) + 1 from messages where room_id = ?), now(), now()) "
                        + "returning id",
                Long.class, roomId, visibility, privateMemberId, senderMemberId, senderKind, kind, body, roomId);
    }

    private void insertFollowup(long memberId, long taskId, long questionMessageId, long replyMessageId) {
        jdbc.update("insert into followups (room_id, member_id, local_date, task_id, question_message_id, "
                        + "reply_message_id, responded_at, created_at, updated_at) "
                        + "values (?, ?, date '2026-12-14', ?, ?, ?, now(), now(), now())",
                ROOM, memberId, taskId, questionMessageId, replyMessageId);
    }
}
