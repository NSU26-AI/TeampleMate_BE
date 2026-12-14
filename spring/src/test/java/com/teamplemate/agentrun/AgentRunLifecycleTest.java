/*
 * 에이전트 실행의 시작 점유(claim)와 종료 처리(finish)의 수용 기준을 고정하는 통합 테스트(이슈 #34 작업 1).
 * 대상: AgentRunService.claim/finish, AgentRun.markSucceeded/markFailed, RunLaunch, RunOutcome.
 * 기준: task-1-brief, CLAUDE.md 7절(실행 종료 시각은 방 시계), AI 규칙(threadId 형식).
 *
 * 막으려는 것: 같은 실행을 두 번 시작해 에이전트가 두 번 돌거나, 이미 LIMITED(한도 초과)·INTERRUPTED(승인 대기)인
 * 실행을 종료 처리가 SUCCEEDED/FAILED로 덮어써서 상태가 사라지는 일.
 * 실행 행은 SQL로 넣어 원하는 상태를 직접 만든다(ToolBudgetTest와 같은 방식).
 */
package com.teamplemate.agentrun;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.agentrun.entity.AgentRun;
import com.teamplemate.agentrun.entity.RunVisibility;
import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.agentrun.service.RunLaunch;
import com.teamplemate.agentrun.service.RunOutcome;
import com.teamplemate.agentrun.service.TriggerType;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.FakeRoomClockPort;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class AgentRunLifecycleTest {

    private static final long ROOM = 1L;
    private static final long MEMBER = 10L;
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");
    private static final Instant EARLIER = Instant.parse("2026-12-13T12:00:00Z");

    private static final long RUN = 600L;
    private static final long PRIVATE_RUN = 601L;

    private final JdbcTemplate jdbc;
    private final AgentRunService runs;
    private final FakeRoomClockPort clock;

    @Autowired
    AgentRunLifecycleTest(JdbcTemplate jdbc, AgentRunService runs, FakeRoomClockPort clock) {
        this.jdbc = jdbc;
        this.runs = runs;
        this.clock = clock;
    }

    @BeforeEach
    void reset() {
        jdbc.execute("truncate table agent_steps, agent_runs restart identity cascade");
        clock.clear();
        clock.setRoomNow(ROOM, NOW);
        clock.setRoomZone(ROOM, ZoneId.of("Asia/Seoul"));
        seedRun(RUN, "TEAM", null, "QUEUED");
    }

    // ---------------------------------------------------------------------------
    // claim: 시작 점유
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("claim은 QUEUED를 RUNNING으로 한 번만 바꾼다")
    void claimSucceedsOnlyOnce() {
        Optional<RunLaunch> first = runs.claim(RUN);

        assertThat(first).isPresent();
        assertThat(status(RUN)).isEqualTo("RUNNING");
        // 두 번째 호출은 이미 RUNNING이라 점유하지 못한다(같은 실행이 두 번 돌면 안 된다)
        assertThat(runs.claim(RUN)).isEmpty();
        assertThat(status(RUN)).isEqualTo("RUNNING");
    }

    @ParameterizedTest
    @ValueSource(strings = {"RUNNING", "INTERRUPTED", "SUCCEEDED", "FAILED", "LIMITED"})
    @DisplayName("QUEUED가 아닌 실행은 claim이 빈 값을 돌려주고 상태를 바꾸지 않는다")
    void claimRejectsNonQueued(String current) {
        jdbc.update("update agent_runs set status = ? where id = ?", current, RUN);

        assertThat(runs.claim(RUN)).isEmpty();
        assertThat(status(RUN)).isEqualTo(current);
    }

    @Test
    @DisplayName("없는 실행 ID는 claim이 빈 값을 돌려준다")
    void claimMissingRunIsEmpty() {
        assertThat(runs.claim(999L)).isEmpty();
    }

    @Test
    @DisplayName("TEAM 실행의 RunLaunch는 threadId가 room:{roomId}이고 소유자가 없으며 context는 nowAt뿐이다")
    void teamLaunchCarriesRoomThread() {
        RunLaunch launch = runs.claim(RUN).orElseThrow();

        assertThat(launch.runId()).isEqualTo(RUN);
        assertThat(launch.roomId()).isEqualTo(ROOM);
        assertThat(launch.trigger()).isEqualTo(TriggerType.HOURLY);
        assertThat(launch.triggerKey()).isEqualTo("seed-" + RUN);
        assertThat(launch.visibility()).isEqualTo(RunVisibility.TEAM);
        assertThat(launch.privateMemberId()).isNull();
        // AI 체크포인트 규칙의 thread_id. 엔티티의 checkpointThreadId(room-1)와 다른 값이다
        assertThat(launch.threadId()).isEqualTo("room:1");
        assertThat(launch.context()).containsOnlyKeys("nowAt");
    }

    @Test
    @DisplayName("PRIVATE 실행의 RunLaunch는 threadId가 room:{roomId}:private:{memberId}이고 소유자를 담는다")
    void privateLaunchCarriesPrivateThread() {
        seedRun(PRIVATE_RUN, "PRIVATE", MEMBER, "QUEUED");

        RunLaunch launch = runs.claim(PRIVATE_RUN).orElseThrow();

        assertThat(launch.visibility()).isEqualTo(RunVisibility.PRIVATE);
        assertThat(launch.privateMemberId()).isEqualTo(MEMBER);
        assertThat(launch.threadId()).isEqualTo("room:1:private:10");
    }

    // ---------------------------------------------------------------------------
    // finish: 종료 처리
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("finish(COMPLETED)는 RUNNING을 SUCCEEDED로 하고 endedAt을 방 시계로 적는다")
    void completedMarksSucceededWithRoomClock() {
        runs.claim(RUN);

        runs.finish(RUN, RunOutcome.COMPLETED);

        assertThat(status(RUN)).isEqualTo("SUCCEEDED");
        assertThat(endedAt(RUN)).isEqualTo(NOW);
    }

    @ParameterizedTest
    @EnumSource(value = RunOutcome.class, names = {"ERROR", "TOOL_RESULT_UNKNOWN"})
    @DisplayName("finish(ERROR)와 finish(TOOL_RESULT_UNKNOWN)은 RUNNING을 FAILED로 하고 endedAt을 적는다")
    void errorMarksFailed(RunOutcome outcome) {
        runs.claim(RUN);

        runs.finish(RUN, outcome);

        assertThat(status(RUN)).isEqualTo("FAILED");
        assertThat(endedAt(RUN)).isEqualTo(NOW);
    }

    @Test
    @DisplayName("finish(TOOL_BUDGET_EXCEEDED)는 RUNNING을 LIMITED로 한다")
    void budgetExceededMarksLimited() {
        runs.claim(RUN);

        runs.finish(RUN, RunOutcome.TOOL_BUDGET_EXCEEDED);

        assertThat(status(RUN)).isEqualTo("LIMITED");
        assertThat(endedAt(RUN)).isEqualTo(NOW);
    }

    @ParameterizedTest
    @EnumSource(RunOutcome.class)
    @DisplayName("INTERRUPTED 실행은 어떤 outcome으로도 finish가 바꾸지 않는다")
    void interruptedIsNotChangedByFinish(RunOutcome outcome) {
        jdbc.update("update agent_runs set status = 'INTERRUPTED' where id = ?", RUN);

        runs.finish(RUN, outcome);

        assertThat(status(RUN)).isEqualTo("INTERRUPTED");
        // 멈춘 것은 끝난 것이 아니라 종료 시각이 없다
        assertThat(endedAtOrNull(RUN)).isNull();
    }

    @ParameterizedTest
    @EnumSource(RunOutcome.class)
    @DisplayName("LIMITED 실행은 finish(COMPLETED)를 포함해 어떤 outcome으로도 바뀌지 않고 endedAt도 유지된다")
    void limitedIsNotChangedByFinish(RunOutcome outcome) {
        // 도구 한도 초과로 이미 LIMITED가 된 뒤, 에이전트 그래프가 정상 종료로 보고하는 상황
        jdbc.update("update agent_runs set status = 'LIMITED', ended_at = ? where id = ?",
                Timestamp.from(EARLIER), RUN);

        runs.finish(RUN, outcome);

        assertThat(status(RUN)).isEqualTo("LIMITED");
        assertThat(endedAt(RUN)).isEqualTo(EARLIER);
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUCCEEDED", "FAILED"})
    @DisplayName("이미 끝난 실행은 finish가 다시 바꾸지 않는다")
    void terminalIsNotChangedByFinish(String terminal) {
        jdbc.update("update agent_runs set status = ?, ended_at = ? where id = ?", terminal,
                Timestamp.from(EARLIER), RUN);

        runs.finish(RUN, RunOutcome.ERROR);
        runs.finish(RUN, RunOutcome.COMPLETED);

        assertThat(status(RUN)).isEqualTo(terminal);
        assertThat(endedAt(RUN)).isEqualTo(EARLIER);
    }

    @ParameterizedTest
    @EnumSource(value = RunOutcome.class, names = {"COMPLETED", "TOOL_BUDGET_EXCEEDED", "TOOL_RESULT_UNKNOWN"})
    @DisplayName("QUEUED 실행은 ERROR 외의 outcome으로는 finish가 바꾸지 않는다")
    void queuedIsNotChangedByNonErrorFinish(RunOutcome outcome) {
        runs.finish(RUN, outcome);

        assertThat(status(RUN)).isEqualTo("QUEUED");
        assertThat(endedAtOrNull(RUN)).isNull();
    }

    @Test
    @DisplayName("QUEUED 실행도 finish(ERROR)는 FAILED로 닫고 endedAt을 방 시계로 적는다(스레드풀 포화로 시작 못 한 실행)")
    void queuedIsFailedByErrorFinish() {
        runs.finish(RUN, RunOutcome.ERROR);

        assertThat(status(RUN)).isEqualTo("FAILED");
        assertThat(endedAt(RUN)).isEqualTo(NOW);
    }

    // ---------------------------------------------------------------------------
    // 엔티티 상태 전이
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("markSucceeded와 markFailed는 RUNNING과 QUEUED에서 종료 시각을 적고 상태를 바꾼다")
    void entityTransitionsFromLiveStates() {
        AgentRun running = AgentRun.queue(ROOM, TriggerType.HOURLY, "k1", RunVisibility.TEAM, null);
        running.markRunning();
        running.markSucceeded(NOW);
        assertThat(running.getStatus().name()).isEqualTo("SUCCEEDED");
        assertThat(running.getEndedAt()).isEqualTo(NOW);

        AgentRun queued = AgentRun.queue(ROOM, TriggerType.HOURLY, "k2", RunVisibility.TEAM, null);
        queued.markFailed(NOW);
        assertThat(queued.getStatus().name()).isEqualTo("FAILED");
        assertThat(queued.getEndedAt()).isEqualTo(NOW);
    }

    @Test
    @DisplayName("이미 끝났거나 멈춘 실행에 markSucceeded·markFailed를 하면 INVALID_STATE다")
    void entityTransitionsRejectClosedStates() {
        AgentRun interrupted = AgentRun.queue(ROOM, TriggerType.HOURLY, "k3", RunVisibility.TEAM, null);
        interrupted.markInterrupted();
        AgentRun limited = AgentRun.queue(ROOM, TriggerType.HOURLY, "k4", RunVisibility.TEAM, null);
        limited.markLimited(NOW);
        AgentRun succeeded = AgentRun.queue(ROOM, TriggerType.HOURLY, "k5", RunVisibility.TEAM, null);
        succeeded.markSucceeded(NOW);

        for (AgentRun closed : List.of(interrupted, limited, succeeded)) {
            assertThatThrownBy(() -> closed.markSucceeded(NOW))
                    .isInstanceOfSatisfying(ApiException.class,
                            e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_STATE));
            assertThatThrownBy(() -> closed.markFailed(NOW))
                    .isInstanceOfSatisfying(ApiException.class,
                            e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_STATE));
        }
    }

    // ---------------------------------------------------------------------------
    // 준비용 도우미
    // ---------------------------------------------------------------------------

    private void seedRun(long id, String visibility, Long privateMemberId, String status) {
        jdbc.update("insert into agent_runs (id, room_id, trigger_kind, trigger_key, status, visibility, "
                        + "private_member_id, checkpoint_thread_id, created_at, updated_at) "
                        + "overriding system value values (?, ?, 'HOURLY', ?, ?, ?, ?, ?, now(), now())",
                id, ROOM, "seed-" + id, status, visibility, privateMemberId,
                "room-" + ROOM + (privateMemberId == null ? "" : "-member-" + privateMemberId));
    }

    private String status(long runId) {
        return jdbc.queryForObject("select status from agent_runs where id = ?", String.class, runId);
    }

    private Instant endedAt(long runId) {
        Instant at = endedAtOrNull(runId);
        assertThat(at).as("실행 %d의 ended_at", runId).isNotNull();
        return at;
    }

    private Instant endedAtOrNull(long runId) {
        Map<String, Object> row = jdbc.queryForMap("select ended_at from agent_runs where id = ?", runId);
        Timestamp ts = (Timestamp) row.get("ended_at");
        return ts == null ? null : ts.toInstant();
    }
}
