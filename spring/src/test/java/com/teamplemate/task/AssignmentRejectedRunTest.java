/*
 * 담당 제안 거절 시 에이전트 실행(ASSIGNMENT_REJECTED) 생성의 수용 기준을 고정하는 통합 테스트(이슈 #34 작업 7).
 * 대상: TaskAssignmentService.respond(거절 분기), AgentRunService.start.
 * 기준: task-7-brief(거절을 저장한 같은 트랜잭션에서 start(roomId, ASSIGNMENT_REJECTED, String.valueOf(offerId))), PRD 트리거 7종.
 *
 * 막으려는 것: 거절은 저장됐는데 재배분 판단 실행이 빠지는 일(또는 그 반대: 거절이 롤백됐는데 실행만 남는 일),
 *              수락에 실행이 생기는 일, 재시도 요청이 실행을 늘리는 일.
 * 서비스를 직접 부른다(HTTP는 TaskAssignmentApiTest가 확인한다). 실행의 자동 시작은 테스트 기본 설정으로 꺼져 있다.
 */
package com.teamplemate.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.agentrun.service.TriggerType;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.task.port.AssigneeCandidatePort.AssigneeProfile;
import com.teamplemate.task.port.FakeAssigneeCandidatePort;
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
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class AssignmentRejectedRunTest {

    private static final long ROOM = 1L;
    private static final long ME = 10L;
    private static final long MATE = 11L;
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");
    private static final Instant DUE = Instant.parse("2026-12-20T09:00:00Z");

    private final JdbcTemplate jdbc;
    private final TaskCreationService creation;
    private final TaskAssignmentService assignments;
    private final FakeRoomClockPort clock;
    private final FakeAssigneeCandidatePort candidates;
    private final TransactionTemplate tx;

    // 실제 동작은 그대로 두고, 특정 테스트에서만 start가 실패하게 만든다(거절과 실행이 한 트랜잭션인지 확인)
    @MockitoSpyBean
    AgentRunService runs;

    @Autowired
    AssignmentRejectedRunTest(JdbcTemplate jdbc, TaskCreationService creation, TaskAssignmentService assignments,
            FakeRoomClockPort clock, FakeAssigneeCandidatePort candidates, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.creation = creation;
        this.assignments = assignments;
        this.clock = clock;
        this.candidates = candidates;
        this.tx = new TransactionTemplate(txManager);
    }

    @BeforeEach
    void reset() {
        jdbc.execute("truncate table followups, messages, agent_steps, agent_runs, task_rubric_links, "
                + "task_events, task_steps, task_assignments, tasks restart identity cascade");
        clock.clear();
        candidates.clear();
        clock.setRoomNow(ROOM, NOW);
        clock.setRoomZone(ROOM, ZoneId.of("Asia/Seoul"));
        candidates.setProfiles(ROOM, List.of(
                new AssigneeProfile(ME, Set.of(), 300, false),
                new AssigneeProfile(MATE, Set.of(), 300, false)));
    }

    @Test
    @DisplayName("거절하면 ASSIGNMENT_REJECTED 실행이 하나 생긴다: 키=제안 ID, TEAM, QUEUED")
    void rejectCreatesOneRun() {
        long taskId = task();
        long offerId = propose(taskId, MATE);

        assignments.respond(ROOM, taskId, offerId, MATE, false, "시간이 없어요");

        Map<String, Object> run = jdbc.queryForMap("select * from agent_runs");
        assertThat(count("agent_runs")).isEqualTo(1);
        assertThat(run.get("trigger_kind")).isEqualTo(TriggerType.ASSIGNMENT_REJECTED.name());
        assertThat(run.get("trigger_key")).isEqualTo(String.valueOf(offerId));
        assertThat(run.get("room_id")).isEqualTo(ROOM);
        assertThat(run.get("status")).isEqualTo("QUEUED");
        assertThat(run.get("visibility")).isEqualTo("TEAM");
        assertThat(statusOf(offerId)).isEqualTo("REJECTED");
    }

    @Test
    @DisplayName("수락하면 실행이 생기지 않는다")
    void acceptCreatesNoRun() {
        long taskId = task();
        long offerId = propose(taskId, MATE);

        assignments.respond(ROOM, taskId, offerId, MATE, true, null);

        assertThat(statusOf(offerId)).isEqualTo("ACCEPTED");
        assertThat(count("agent_runs")).isZero();
    }

    @Test
    @DisplayName("거절을 두 번 요청(재시도)해도 실행은 하나다: 두 번째는 이미 응답한 제안이라 거절된다")
    void retriedRejectKeepsOneRun() {
        long taskId = task();
        long offerId = propose(taskId, MATE);
        assignments.respond(ROOM, taskId, offerId, MATE, false, null);

        assertThatThrownBy(() -> assignments.respond(ROOM, taskId, offerId, MATE, false, null))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_STATE));

        assertThat(count("agent_runs")).isEqualTo(1);
    }

    @Test
    @DisplayName("같은 할 일에서 다른 제안을 또 거절하면 제안 ID가 다르므로 실행이 하나 더 생긴다")
    void eachRejectedOfferHasOwnRun() {
        long taskId = task();
        long first = propose(taskId, MATE);
        assignments.respond(ROOM, taskId, first, MATE, false, null);
        assignments.proposeDirect(ROOM, taskId, ME, "다음 후보", false);
        long second = jdbc.queryForObject(
                "select id from task_assignments where task_id = ? and status = 'PROPOSED'", Long.class, taskId);

        assignments.respond(ROOM, taskId, second, ME, false, null);

        assertThat(jdbc.queryForList("select trigger_key from agent_runs order by id", String.class))
                .containsExactly(String.valueOf(first), String.valueOf(second));
    }

    @Test
    @DisplayName("거절 처리가 롤백되면 실행도 남지 않는다(같은 트랜잭션)")
    void rollbackLeavesNoRun() {
        long taskId = task();
        long offerId = propose(taskId, MATE);

        // 거절 뒤 바깥 트랜잭션이 실패하는 상황. 실행이 별도 트랜잭션으로 커밋됐다면 여기서 남는다
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            assignments.respond(ROOM, taskId, offerId, MATE, false, null);
            throw new IllegalStateException("바깥 트랜잭션 실패");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(statusOf(offerId)).isEqualTo("PROPOSED");
        assertThat(count("agent_runs")).isZero();
    }

    @Test
    @DisplayName("실행 생성이 실패하면 거절도 저장되지 않는다(제안은 PROPOSED로 남는다)")
    void runCreationFailureRollsBackRejection() {
        long taskId = task();
        long offerId = propose(taskId, MATE);
        doThrow(new IllegalStateException("실행 생성 실패")).when(runs)
                .start(anyLong(), any(TriggerType.class), any(String.class));

        assertThatThrownBy(() -> assignments.respond(ROOM, taskId, offerId, MATE, false, null))
                .isInstanceOf(IllegalStateException.class);

        assertThat(statusOf(offerId)).isEqualTo("PROPOSED");
        assertThat(count("agent_runs")).isZero();
    }

    // ---------------------------------------------------------------------------
    // 준비 도우미
    // ---------------------------------------------------------------------------

    private long task() {
        return creation.createManual(ROOM, ME, new NewTaskCommand("발표 자료 만들기", null, DUE, null,
                List.of(), 90, List.of("초안", "검토", "정리"), List.of(), null));
    }

    // 제안을 만들고 그 ID를 돌려준다. 제안 단계에서는 실행이 생기지 않는다
    private long propose(long taskId, long memberId) {
        assignments.proposeDirect(ROOM, taskId, memberId, "테스트 준비", false);
        return jdbc.queryForObject("select id from task_assignments where task_id = ? and status = 'PROPOSED'",
                Long.class, taskId);
    }

    private String statusOf(long offerId) {
        return jdbc.queryForObject("select status from task_assignments where id = ?", String.class, offerId);
    }

    private int count(String table) {
        return jdbc.queryForObject("select count(*) from " + table, Integer.class);
    }
}
