/*
 * 고충 처리 실행의 thread, 중단(INTERRUPTED), 재개(resume)의 수용 기준을 고정하는 통합 테스트(이슈 #51 작업 1).
 * 대상: AgentRunService.claim/finish/claimResume/closeInterrupted/isInterrupted, AgentRun.markResumed,
 *       AgentRunWorker.resume.
 * 기준: task-1-brief, ERD "에이전트·리포트"(고충별 PRIVATE thread 분리, 재개해도 누적 호출 수 유지),
 *       API 명세 6절(INTERRUPTED 실행은 승인 응답으로만 재개).
 *
 * 막으려는 것:
 *  - 같은 제보자의 고충 두 건이 한 체크포인트를 써서, 승인 대기 중인 고충이 다른 고충의 상태와 섞이는 일
 *  - 승인 대기로 멈춘 실행을 종료 처리가 끝낸 것으로 닫아 재개할 수 없게 되는 일
 *  - 같은 승인으로 두 번 재개해 규칙 투표가 두 번 만들어지는 일
 *  - 재개하면서 도구 8회·쓰기 3회 한도가 다시 처음부터 세어지는 일
 *
 * 자동 시작(auto-start)은 끈 상태라, 실행은 startPrivate로 만들고 claim·resume은 테스트가 직접 부른다.
 */
package com.teamplemate.agentrun;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.agentrun.entity.AgentRun;
import com.teamplemate.agentrun.entity.RunStatus;
import com.teamplemate.agentrun.entity.RunVisibility;
import com.teamplemate.agentrun.port.FakeAgentRunnerPort;
import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.agentrun.service.AgentRunWorker;
import com.teamplemate.agentrun.service.RunLaunch;
import com.teamplemate.agentrun.service.RunOutcome;
import com.teamplemate.agentrun.service.TriggerType;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.FakeRoomClockPort;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class ComplaintRunResumeTest {

    private static final long ROOM = 1L;
    private static final long MEMBER = 10L;
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");
    private static final Instant LATER = Instant.parse("2026-12-14T09:00:00Z");
    private static final Duration WAIT = Duration.ofSeconds(5);

    private final JdbcTemplate jdbc;
    private final AgentRunService runs;
    private final AgentRunWorker worker;
    private final FakeAgentRunnerPort runner;
    private final FakeRoomClockPort clock;
    private final ThreadPoolTaskExecutor executor;

    @Autowired
    ComplaintRunResumeTest(JdbcTemplate jdbc, AgentRunService runs, AgentRunWorker worker,
            FakeAgentRunnerPort runner, FakeRoomClockPort clock,
            @Qualifier("agentRunExecutor") ThreadPoolTaskExecutor executor) {
        this.jdbc = jdbc;
        this.runs = runs;
        this.worker = worker;
        this.runner = runner;
        this.clock = clock;
        this.executor = executor;
    }

    @BeforeEach
    void reset() {
        // 앞 테스트의 비동기 재개가 끝난 뒤에 행과 Fake를 비운다
        awaitExecutorIdle();
        jdbc.execute("truncate table agent_steps, agent_runs restart identity cascade");
        runner.clear();
        clock.clear();
        clock.setRoomNow(ROOM, NOW);
        clock.setRoomZone(ROOM, ZoneId.of("Asia/Seoul"));
    }

    // ---------------------------------------------------------------------------
    // 고충별 thread
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("같은 제보자의 고충 실행도 threadId는 고충마다 다르다")
    void 고충_실행의_threadId는_고충별이다() {
        long first = complaintRun("complaint-1");
        long second = complaintRun("complaint-2");

        assertThat(runs.claim(first).orElseThrow().threadId()).isEqualTo("room:1:private:10:complaint:1");
        assertThat(runs.claim(second).orElseThrow().threadId()).isEqualTo("room:1:private:10:complaint:2");
    }

    @Test
    @DisplayName("고충 처리가 아니거나, 공개 실행이거나, 키가 complaint-<번호>가 아니면 threadId에 고충을 붙이지 않는다")
    void 고충_실행이_아니면_threadId는_기존_형식이다() {
        long otherTrigger = runs.startPrivate(ROOM, TriggerType.REPLY, "complaint-1", MEMBER);
        long team = runs.start(ROOM, TriggerType.COMPLAINT_BATCH, "complaint-2");
        long otherKey = complaintRun("batch-2026-12-14");

        assertThat(runs.claim(otherTrigger).orElseThrow().threadId()).isEqualTo("room:1:private:10");
        assertThat(runs.claim(team).orElseThrow().threadId()).isEqualTo("room:1");
        assertThat(runs.claim(otherKey).orElseThrow().threadId()).isEqualTo("room:1:private:10");
    }

    // ---------------------------------------------------------------------------
    // 중단 결과
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("중단한 실행에 INTERRUPTED 결과가 와도 INTERRUPTED로 남고 종료 시각이 없다")
    void 중단_결과는_실행을_INTERRUPTED로_둔다() {
        long runId = claimedComplaintRun();
        runs.interrupt(runId);

        runs.finish(runId, RunOutcome.INTERRUPTED);

        assertThat(status(runId)).isEqualTo("INTERRUPTED");
        assertThat(endedAt(runId)).isNull();
    }

    @Test
    @DisplayName("중단 도구 호출 없이 INTERRUPTED 결과가 오면 RUNNING 실행을 FAILED로 닫는다")
    void 중단하지_않은_실행의_중단_결과는_FAILED로_닫는다() {
        // A108을 거치지 않으면 승인 응답이 올 곳이 없어 RUNNING에 영구히 남는다. 실패로 닫아 드러낸다
        long runId = claimedComplaintRun();

        runs.finish(runId, RunOutcome.INTERRUPTED);

        assertThat(status(runId)).isEqualTo("FAILED");
        assertThat(endedAt(runId)).isEqualTo(NOW);
    }

    // ---------------------------------------------------------------------------
    // 재개 점유
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("claimResume은 INTERRUPTED를 RUNNING으로 한 번만 바꾼다")
    void 재개는_한_번만_점유된다() {
        long runId = interruptedComplaintRun();

        Optional<RunLaunch> first = runs.claimResume(runId);
        Optional<RunLaunch> second = runs.claimResume(runId);

        assertThat(first).isPresent();
        assertThat(second).isEmpty();
        assertThat(status(runId)).isEqualTo("RUNNING");
    }

    @Test
    @DisplayName("두 스레드가 동시에 claimResume을 불러도 하나만 점유한다")
    void 동시_재개는_하나만_점유한다() throws Exception {
        long runId = interruptedComplaintRun();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch startGate = new CountDownLatch(1);
            List<Future<Optional<RunLaunch>>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> {
                    startGate.await();
                    return runs.claimResume(runId);
                }));
            }
            startGate.countDown();

            List<Optional<RunLaunch>> results = new ArrayList<>();
            for (Future<Optional<RunLaunch>> future : futures) {
                results.add(future.get(10, TimeUnit.SECONDS));
            }

            assertThat(results).filteredOn(Optional::isPresent).hasSize(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("재개의 RunLaunch는 claim과 같은 thread와 문맥을 쓰고 nowAt은 재개 시점의 방 시각이다")
    void 재개는_claim과_같은_thread와_문맥을_쓴다() {
        long runId = complaintRun("complaint-1");
        RunLaunch started = runs.claim(runId).orElseThrow();
        runs.interrupt(runId);
        // 승인은 몇 시간 뒤에 온다
        clock.setRoomNow(ROOM, LATER);

        RunLaunch resumed = runs.claimResume(runId).orElseThrow();

        assertThat(resumed.runId()).isEqualTo(runId);
        assertThat(resumed.roomId()).isEqualTo(ROOM);
        assertThat(resumed.trigger()).isEqualTo(TriggerType.COMPLAINT_BATCH);
        assertThat(resumed.triggerKey()).isEqualTo("complaint-1");
        assertThat(resumed.visibility()).isEqualTo(RunVisibility.PRIVATE);
        assertThat(resumed.privateMemberId()).isEqualTo(MEMBER);
        assertThat(resumed.threadId()).isEqualTo(started.threadId()).isEqualTo("room:1:private:10:complaint:1");
        assertThat(resumed.context()).containsOnlyKeys(started.context().keySet().toArray(String[]::new))
                .containsEntry("nowAt", LATER.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"QUEUED", "RUNNING", "SUCCEEDED", "FAILED", "LIMITED"})
    @DisplayName("INTERRUPTED가 아닌 실행은 재개하지 않고 상태를 바꾸지 않는다")
    void INTERRUPTED가_아니면_재개하지_않는다(String current) {
        long runId = complaintRun("complaint-1");
        setStatus(runId, current);

        assertThat(runs.claimResume(runId)).isEmpty();
        assertThat(status(runId)).isEqualTo(current);
    }

    @Test
    @DisplayName("없는 실행 ID는 claimResume이 빈 값을 돌려준다")
    void 없는_실행은_재개하지_않는다() {
        assertThat(runs.claimResume(999L)).isEmpty();
    }

    @Test
    @DisplayName("재개해도 도구 호출 순번과 쓰기 3회 한도는 중단 전부터 이어서 센다")
    void 재개해도_누적_호출_수를_초기화하지_않는다() {
        long runId = claimedComplaintRun();
        runs.reserveStep(ROOM, runId, "tool_a", "사유", true);
        runs.reserveStep(ROOM, runId, "tool_b", "사유", true);
        runs.interrupt(runId);
        runs.claimResume(runId).orElseThrow();

        assertThat(runs.reserveStep(ROOM, runId, "tool_c", "사유", true)).isEqualTo(3);
        assertThatThrownBy(() -> runs.reserveStep(ROOM, runId, "tool_d", "사유", true))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.TOOL_BUDGET_EXCEEDED));
        assertThat(status(runId)).isEqualTo("LIMITED");
    }

    // ---------------------------------------------------------------------------
    // 재개 없이 닫기, 중단 여부
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("closeInterrupted는 INTERRUPTED를 SUCCEEDED로 닫고 종료 시각을 방 시계로 적는다")
    void closeInterrupted는_SUCCEEDED로_닫는다() {
        long runId = interruptedComplaintRun();
        clock.setRoomNow(ROOM, LATER);

        runs.closeInterrupted(runId);

        assertThat(status(runId)).isEqualTo("SUCCEEDED");
        assertThat(endedAt(runId)).isEqualTo(LATER);
    }

    @ParameterizedTest
    @ValueSource(strings = {"QUEUED", "RUNNING", "SUCCEEDED", "FAILED", "LIMITED"})
    @DisplayName("closeInterrupted는 INTERRUPTED가 아닌 실행을 무시한다(예외도 없다)")
    void closeInterrupted는_그_밖의_상태를_무시한다(String current) {
        long runId = complaintRun("complaint-1");
        setStatus(runId, current);

        runs.closeInterrupted(runId);

        assertThat(status(runId)).isEqualTo(current);
        assertThat(endedAt(runId)).isNull();
    }

    @Test
    @DisplayName("isInterrupted는 INTERRUPTED 실행에만 true다(없는 실행은 false)")
    void isInterrupted는_중단된_실행만_참이다() {
        long runId = claimedComplaintRun();
        assertThat(runs.isInterrupted(runId)).isFalse();

        runs.interrupt(runId);

        assertThat(runs.isInterrupted(runId)).isTrue();
        assertThat(runs.isInterrupted(999L)).isFalse();
    }

    @Test
    @DisplayName("markResumed는 INTERRUPTED를 RUNNING으로 바꾸고, 다른 상태에서는 INVALID_STATE다")
    void markResumed는_중단된_실행만_되살린다() {
        AgentRun interrupted = entity("k1");
        interrupted.markRunning();
        interrupted.markInterrupted();

        interrupted.markResumed();

        assertThat(interrupted.getStatus()).isEqualTo(RunStatus.RUNNING);
        assertThat(interrupted.getEndedAt()).isNull();

        AgentRun queued = entity("k2");
        AgentRun succeeded = entity("k3");
        succeeded.markSucceeded(NOW);
        AgentRun failed = entity("k4");
        failed.markFailed(NOW);
        AgentRun limited = entity("k5");
        limited.markLimited(NOW);
        // interrupted는 위에서 RUNNING이 됐으므로 RUNNING 거절도 함께 확인한다
        for (AgentRun run : List.of(interrupted, queued, succeeded, failed, limited)) {
            RunStatus before = run.getStatus();
            assertThatThrownBy(run::markResumed)
                    .isInstanceOfSatisfying(ApiException.class,
                            e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_STATE));
            assertThat(run.getStatus()).isEqualTo(before);
        }
    }

    // ---------------------------------------------------------------------------
    // 워커의 재개
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("worker.resume은 어댑터의 resume을 한 번 부르고 결과로 닫으며, 다시 불러도 또 부르지 않는다")
    void 워커는_재개를_한_번_실행하고_결과로_닫는다() {
        long runId = interruptedComplaintRun();

        worker.resume(runId);
        await().atMost(WAIT).untilAsserted(() -> assertThat(status(runId)).isEqualTo("SUCCEEDED"));
        worker.resume(runId);
        awaitExecutorIdle();

        assertThat(runner.resumes()).singleElement().satisfies(launch -> {
            assertThat(launch.runId()).isEqualTo(runId);
            assertThat(launch.threadId()).isEqualTo("room:1:private:10:complaint:1");
        });
        // 재개는 새 실행(run)이 아니다
        assertThat(runner.launches()).isEmpty();
    }

    @Test
    @DisplayName("어댑터의 resume이 실패하면 실행을 FAILED로 닫는다(RUNNING에 방치하지 않는다)")
    void 워커는_재개_실패를_FAILED로_닫는다() {
        long runId = interruptedComplaintRun();
        runner.fails(new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE));

        worker.resume(runId);

        await().atMost(WAIT).untilAsserted(() -> assertThat(status(runId)).isEqualTo("FAILED"));
        assertThat(endedAt(runId)).isEqualTo(NOW);
    }

    // ---------------------------------------------------------------------------
    // 준비용 도우미
    // ---------------------------------------------------------------------------

    private long complaintRun(String triggerKey) {
        return runs.startPrivate(ROOM, TriggerType.COMPLAINT_BATCH, triggerKey, MEMBER);
    }

    private long claimedComplaintRun() {
        long runId = complaintRun("complaint-1");
        runs.claim(runId).orElseThrow();
        return runId;
    }

    private long interruptedComplaintRun() {
        long runId = claimedComplaintRun();
        runs.interrupt(runId);
        return runId;
    }

    private static AgentRun entity(String triggerKey) {
        return AgentRun.queue(ROOM, TriggerType.COMPLAINT_BATCH, triggerKey, RunVisibility.PRIVATE, MEMBER);
    }

    private void awaitExecutorIdle() {
        await().atMost(WAIT).until(() -> executor.getActiveCount() == 0
                && executor.getThreadPoolExecutor().getQueue().isEmpty());
    }

    private void setStatus(long runId, String status) {
        jdbc.update("update agent_runs set status = ? where id = ?", status, runId);
    }

    private String status(long runId) {
        return jdbc.queryForObject("select status from agent_runs where id = ?", String.class, runId);
    }

    private Instant endedAt(long runId) {
        Timestamp at = jdbc.queryForObject("select ended_at from agent_runs where id = ?", Timestamp.class, runId);
        return at == null ? null : at.toInstant();
    }
}
