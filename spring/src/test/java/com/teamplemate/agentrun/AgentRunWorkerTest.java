/*
 * 커밋 뒤 비동기 실행기로 AI 실행을 시작하는 연결의 수용 기준을 고정하는 통합 테스트(이슈 #34 작업 3).
 * 대상: AgentRunService.start/startPrivate의 RunQueued 이벤트 발행, RunQueuedListener(AFTER_COMMIT),
 *       AgentRunWorker.execute(@Async("agentRunExecutor")), agentRunExecutor(core 2, max 2, queue 20).
 * 기준: task-3-brief, CLAUDE.md 3절(@Async + 제한된 ThreadPoolTaskExecutor), spring.md(포화되면 명시적으로 실패를 기록).
 *
 * 막으려는 것:
 *  - 커밋 전에(또는 롤백된 뒤에) AI가 호출되어, 존재하지 않는 실행을 AI가 돌리는 일
 *  - 같은 키로 다시 start해도 이벤트가 또 나가 에이전트가 두 번 도는 일
 *  - 동시에 두 스레드가 같은 실행을 점유해 어댑터가 두 번 불리는 일
 *  - 스레드풀이 가득 찼을 때 실행이 QUEUED로 남아 조용히 사라지는 일
 *  - 어댑터의 예외가 실행을 RUNNING에 방치하는 일
 *
 * 비동기 완료는 Awaitility로 기다린다(짧은 한도 5초). "호출되지 않음"은 일정 시간 동안 변하지 않는지로 확인한다.
 * 컨텍스트가 테스트 사이에 재사용되므로 @BeforeEach에서 실행기가 한가해질 때까지 기다린 뒤 Fake와 실행 행을 초기화한다.
 */
package com.teamplemate.agentrun;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = "teamplemate.agent-run.auto-start=true")
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class AgentRunWorkerTest {

    private static final long ROOM = 1L;
    private static final long MEMBER = 10L;
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");
    private static final Duration WAIT = Duration.ofSeconds(5);
    // "호출되지 않음"을 확인할 때 지켜보는 시간
    private static final Duration QUIET = Duration.ofMillis(700);
    private static final long SEEDED_RUN = 700L;

    private final JdbcTemplate jdbc;
    private final AgentRunService runs;
    private final AgentRunWorker worker;
    private final FakeAgentRunnerPort runner;
    private final FakeRoomClockPort clock;
    private final ThreadPoolTaskExecutor executor;
    private final TransactionTemplate tx;

    @Autowired
    AgentRunWorkerTest(JdbcTemplate jdbc, AgentRunService runs, AgentRunWorker worker, FakeAgentRunnerPort runner,
            FakeRoomClockPort clock, @Qualifier("agentRunExecutor") ThreadPoolTaskExecutor executor,
            PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.runs = runs;
        this.worker = worker;
        this.runner = runner;
        this.clock = clock;
        this.executor = executor;
        this.tx = new TransactionTemplate(txManager);
    }

    @BeforeEach
    void reset() {
        // 앞 테스트가 남긴 비동기 작업이 끝나기 전에 행을 지우면 엉뚱한 곳에서 실패하므로 먼저 기다린다
        await().atMost(WAIT).until(() -> executor.getActiveCount() == 0
                && executor.getThreadPoolExecutor().getQueue().isEmpty());
        jdbc.execute("truncate table agent_steps, agent_runs restart identity cascade");
        runner.clear();
        clock.clear();
        clock.setRoomNow(ROOM, NOW);
        clock.setRoomZone(ROOM, ZoneId.of("Asia/Seoul"));
    }

    // ---------------------------------------------------------------------------
    // 커밋 뒤 호출(AFTER_COMMIT)
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("AFTER_COMMIT: start 커밋 뒤 Fake 어댑터가 한 번 호출되고 실행이 SUCCEEDED가 된다")
    void adapterCalledOnceAfterCommit() {
        long runId = tx.execute(s -> runs.start(ROOM, TriggerType.REPLY, "msg-1"));

        await().atMost(WAIT).untilAsserted(() -> assertThat(status(runId)).isEqualTo("SUCCEEDED"));
        assertThat(runner.callCount()).isEqualTo(1);
        RunLaunch launch = runner.launches().get(0);
        assertThat(launch.runId()).isEqualTo(runId);
        assertThat(launch.roomId()).isEqualTo(ROOM);
        assertThat(launch.visibility()).isEqualTo(RunVisibility.TEAM);
        // 종료 시각은 방 시계
        assertThat(endedAt(runId)).isEqualTo(NOW);
    }

    @Test
    @DisplayName("롤백되면 어댑터가 호출되지 않고 실행 행도 남지 않는다")
    void adapterNotCalledOnRollback() {
        tx.executeWithoutResult(s -> {
            runs.start(ROOM, TriggerType.REPLY, "msg-rollback");
            s.setRollbackOnly();
        });

        await().during(QUIET).atMost(WAIT).untilAsserted(() -> {
            assertThat(runner.callCount()).isZero();
            assertThat(count()).isZero();
        });
    }

    @Test
    @DisplayName("트랜잭션이 아직 끝나기 전에는 어댑터가 호출되지 않는다")
    void adapterNotCalledBeforeCommit() {
        tx.executeWithoutResult(s -> {
            runs.start(ROOM, TriggerType.REPLY, "msg-before-commit");
            // 커밋 전에는 이벤트가 나가면 안 된다(AI가 아직 보이지 않는 행을 돌리게 된다)
            try {
                Thread.sleep(QUIET.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            assertThat(runner.callCount()).isZero();
        });

        await().atMost(WAIT).untilAsserted(() -> assertThat(runner.callCount()).isEqualTo(1));
    }

    @Test
    @DisplayName("같은 키로 start를 다시 불러도 이벤트가 한 번만 나가 어댑터가 추가로 호출되지 않는다")
    void sameKeyStartPublishesOnce() {
        long first = tx.execute(s -> runs.start(ROOM, TriggerType.REPLY, "msg-dup"));
        await().atMost(WAIT).untilAsserted(() -> assertThat(status(first)).isEqualTo("SUCCEEDED"));
        assertThat(runner.callCount()).isEqualTo(1);

        long second = tx.execute(s -> runs.start(ROOM, TriggerType.REPLY, "msg-dup"));

        assertThat(second).isEqualTo(first);
        await().during(QUIET).atMost(WAIT).untilAsserted(() -> assertThat(runner.callCount()).isEqualTo(1));
        assertThat(count()).isEqualTo(1);
    }

    @Test
    @DisplayName("startPrivate 커밋 뒤에는 PRIVATE RunLaunch로 어댑터가 한 번 호출되고, 같은 키 재호출은 이벤트를 내지 않는다")
    void startPrivatePublishesOnce() {
        long first = tx.execute(s -> runs.startPrivate(ROOM, TriggerType.COMPLAINT_BATCH, "complaint-1", MEMBER));
        await().atMost(WAIT).untilAsserted(() -> assertThat(status(first)).isEqualTo("SUCCEEDED"));

        assertThat(runner.callCount()).isEqualTo(1);
        RunLaunch launch = runner.launches().get(0);
        assertThat(launch.visibility()).isEqualTo(RunVisibility.PRIVATE);
        assertThat(launch.privateMemberId()).isEqualTo(MEMBER);
        // 고충 처리 실행의 thread는 고충별이다(이슈 #51)
        assertThat(launch.threadId()).isEqualTo("room:1:private:10:complaint:1");

        long second = tx.execute(s -> runs.startPrivate(ROOM, TriggerType.COMPLAINT_BATCH, "complaint-1", MEMBER));

        assertThat(second).isEqualTo(first);
        await().during(QUIET).atMost(WAIT).untilAsserted(() -> assertThat(runner.callCount()).isEqualTo(1));
    }

    // ---------------------------------------------------------------------------
    // 어댑터 결과와 종료 상태
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("어댑터가 COMPLETED면 SUCCEEDED")
    void completedBecomesSucceeded() {
        runner.returns(RunOutcome.COMPLETED);

        long runId = tx.execute(s -> runs.start(ROOM, TriggerType.HOURLY, "h-1"));

        await().atMost(WAIT).untilAsserted(() -> assertThat(status(runId)).isEqualTo("SUCCEEDED"));
    }

    @Test
    @DisplayName("어댑터가 TOOL_BUDGET_EXCEEDED면 LIMITED")
    void budgetExceededBecomesLimited() {
        runner.returns(RunOutcome.TOOL_BUDGET_EXCEEDED);

        long runId = tx.execute(s -> runs.start(ROOM, TriggerType.HOURLY, "h-2"));

        await().atMost(WAIT).untilAsserted(() -> assertThat(status(runId)).isEqualTo("LIMITED"));
        assertThat(endedAt(runId)).isEqualTo(NOW);
    }

    @Test
    @DisplayName("어댑터가 TOOL_RESULT_UNKNOWN이면 FAILED")
    void resultUnknownBecomesFailed() {
        runner.returns(RunOutcome.TOOL_RESULT_UNKNOWN);

        long runId = tx.execute(s -> runs.start(ROOM, TriggerType.HOURLY, "h-3"));

        await().atMost(WAIT).untilAsserted(() -> assertThat(status(runId)).isEqualTo("FAILED"));
    }

    @Test
    @DisplayName("어댑터가 ERROR를 돌려주면 FAILED")
    void errorOutcomeBecomesFailed() {
        runner.returns(RunOutcome.ERROR);

        long runId = tx.execute(s -> runs.start(ROOM, TriggerType.HOURLY, "h-4"));

        await().atMost(WAIT).untilAsserted(() -> assertThat(status(runId)).isEqualTo("FAILED"));
    }

    @Test
    @DisplayName("어댑터가 ApiException을 던지면 FAILED")
    void apiExceptionBecomesFailed() {
        runner.fails(new ApiException(ErrorCode.INVALID_STATE));

        long runId = tx.execute(s -> runs.start(ROOM, TriggerType.HOURLY, "h-5"));

        await().atMost(WAIT).untilAsserted(() -> assertThat(status(runId)).isEqualTo("FAILED"));
        assertThat(endedAt(runId)).isEqualTo(NOW);
    }

    @Test
    @DisplayName("어댑터가 RuntimeException을 던지면 FAILED")
    void runtimeExceptionBecomesFailed() {
        runner.fails(new IllegalStateException("AI 서버 연결 실패"));

        long runId = tx.execute(s -> runs.start(ROOM, TriggerType.HOURLY, "h-6"));

        await().atMost(WAIT).untilAsserted(() -> assertThat(status(runId)).isEqualTo("FAILED"));
    }

    @ParameterizedTest
    @EnumSource(value = RunOutcome.class, names = {"COMPLETED", "ERROR"})
    @DisplayName("이미 RUNNING인 실행은 워커가 어댑터를 부르지 않고 상태도 바꾸지 않는다")
    void runningRunIsNotExecuted(RunOutcome outcome) {
        runner.returns(outcome);
        seedRun(SEEDED_RUN, "RUNNING");

        worker.execute(SEEDED_RUN);

        await().during(QUIET).atMost(WAIT).untilAsserted(() -> {
            assertThat(runner.callCount()).isZero();
            assertThat(status(SEEDED_RUN)).isEqualTo("RUNNING");
        });
    }

    @ParameterizedTest
    @EnumSource(value = RunOutcome.class, names = {"COMPLETED", "ERROR"})
    @DisplayName("어댑터가 도는 동안 실행이 LIMITED로 바뀌면 COMPLETED·ERROR를 받아도 LIMITED가 유지된다")
    void limitedDuringRunIsNotOverwritten(RunOutcome outcome) {
        runner.returns(outcome);
        // 호출 중에 도구 한도 초과(reserveStep)로 LIMITED가 된 상황을 재현한다
        runner.onRun(l -> jdbc.update("update agent_runs set status = 'LIMITED' where id = ?", l.runId()));

        long runId = tx.execute(s -> runs.start(ROOM, TriggerType.HOURLY, "h-limited-" + outcome));

        await().atMost(WAIT).until(() -> runner.callCount() == 1 && executor.getActiveCount() == 0);
        assertThat(status(runId)).isEqualTo("LIMITED");
    }

    @Test
    @DisplayName("없는 실행 ID는 워커가 어댑터를 부르지 않고 조용히 끝난다")
    void missingRunIsIgnored() {
        worker.execute(99999L);

        await().during(QUIET).atMost(WAIT).untilAsserted(() -> assertThat(runner.callCount()).isZero());
    }

    // ---------------------------------------------------------------------------
    // 동시 경합
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("같은 QUEUED 실행을 여러 스레드가 동시에 claim해도 한 스레드만 점유한다")
    void concurrentClaimSucceedsOnce() throws Exception {
        seedRun(SEEDED_RUN, "QUEUED");
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    return runs.claim(SEEDED_RUN).isPresent();
                }));
            }
            assertThat(ready.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            go.countDown();
            long claimed = 0;
            for (Future<Boolean> f : results) {
                if (f.get(WAIT.toSeconds(), TimeUnit.SECONDS)) {
                    claimed++;
                }
            }
            assertThat(claimed).isEqualTo(1);
            assertThat(status(SEEDED_RUN)).isEqualTo("RUNNING");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("같은 QUEUED 실행에 여러 스레드가 동시에 워커를 불러도 어댑터는 정확히 한 번만 호출된다")
    void concurrentWorkerCallsAdapterOnce() throws Exception {
        seedRun(SEEDED_RUN, "QUEUED");
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        try {
            List<Future<?>> submitted = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                submitted.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    worker.execute(SEEDED_RUN);
                    return null;
                }));
            }
            assertThat(ready.await(WAIT.toSeconds(), TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<?> f : submitted) {
                f.get(WAIT.toSeconds(), TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        await().atMost(WAIT).untilAsserted(() -> assertThat(status(SEEDED_RUN)).isEqualTo("SUCCEEDED"));
        // 나머지 호출이 모두 끝날 때까지 지켜본 뒤에도 한 번이어야 한다
        await().during(QUIET).atMost(WAIT).untilAsserted(() -> assertThat(runner.callCount()).isEqualTo(1));
    }

    // ---------------------------------------------------------------------------
    // 스레드풀 포화
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("스레드풀이 가득 차 거절되면 실행이 조용히 사라지지 않고 FAILED로 남으며 어댑터는 호출되지 않는다")
    void saturatedPoolMarksRunFailed() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicLong blocked = new AtomicLong();
        // core 2 + queue 20 = 22개를 블로킹 작업으로 채운다
        int capacity = executor.getCorePoolSize() + executor.getThreadPoolExecutor().getQueue().remainingCapacity();
        try {
            for (int i = 0; i < capacity; i++) {
                executor.execute(() -> {
                    blocked.incrementAndGet();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
                // 스레드가 이미 만들어진 풀에서는 작업이 먼저 큐에 쌓여 22개를 채우기 전에 거절될 수 있다.
                // 코어 개수만큼은 실제로 점유될 때까지 기다린 뒤 나머지를 큐에 채운다
                if (i == executor.getCorePoolSize() - 1) {
                    await().atMost(WAIT).until(() -> blocked.get() == executor.getCorePoolSize());
                }
            }
            // 풀이 정말 가득 찼는지 확인한다(검증이 빈 풀에서 통과하지 않도록)
            assertThat(executor.getThreadPoolExecutor().getQueue().remainingCapacity()).isZero();

            long runId = tx.execute(s -> runs.start(ROOM, TriggerType.REPLY, "msg-saturated"));

            await().atMost(WAIT).untilAsserted(() -> assertThat(status(runId)).isEqualTo("FAILED"));
            assertThat(endedAt(runId)).isEqualTo(NOW);
            assertThat(runner.callCount()).isZero();
        } finally {
            release.countDown();
        }
    }

    // ---------------------------------------------------------------------------
    // 준비용 도우미
    // ---------------------------------------------------------------------------

    private void seedRun(long id, String status) {
        jdbc.update("insert into agent_runs (id, room_id, trigger_kind, trigger_key, status, visibility, "
                        + "private_member_id, checkpoint_thread_id, created_at, updated_at) "
                        + "overriding system value values (?, ?, 'HOURLY', ?, ?, 'TEAM', null, ?, now(), now())",
                id, ROOM, "seed-" + id, status, "room-" + ROOM);
    }

    private String status(long runId) {
        return jdbc.queryForObject("select status from agent_runs where id = ?", String.class, runId);
    }

    private long count() {
        return jdbc.queryForObject("select count(*) from agent_runs", Long.class);
    }

    private Instant endedAt(long runId) {
        Timestamp ts = jdbc.queryForObject("select ended_at from agent_runs where id = ?", Timestamp.class, runId);
        assertThat(ts).as("실행 %d의 ended_at", runId).isNotNull();
        return ts.toInstant();
    }
}
