/*
 * 도구 실행 검증, 호출 한도(도구 8회·쓰기 3회), 판단 이유 기록의 수용 기준을 고정하는 통합 테스트(이슈 #28 작업 2).
 * 대상: AgentRunService, ToolCallAspect, @AgentTool이 붙는 A091·A092·A094·A101, AgentStep.complete.
 * 기준: task-2-brief, API 명세 1절 공통 오류와 6절 "서버 내부 실행 계약", CLAUDE.md 7절.
 *
 * 왜 HTTP로 부르나: 한도와 기록은 Aspect(AOP)가 컨트롤러 호출을 감싸서 처리한다. 서비스만 직접 부르면
 * spring-boot-starter-aspectj가 빠져 Aspect가 한 번도 실행되지 않아도 테스트가 통과할 수 있다.
 * 그래서 실제 AI 서버처럼 HTTP로 부른 뒤 agent_steps, agent_runs 행을 SQL로 확인한다.
 *
 * 실행 행은 SQL로 넣는다. 상태(SUCCEEDED 등)와 트리거를 원하는 값으로 만들기 위해서다.
 */
package com.teamplemate.agentrun;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.jayway.jsonpath.JsonPath;
import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.agentrun.entity.AgentStep;
import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.agentrun.service.TriggerType;
import com.teamplemate.conversation.port.FakeMilestonePort;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.task.port.AssigneeCandidatePort.AssigneeProfile;
import com.teamplemate.task.port.FakeAssigneeCandidatePort;
import com.teamplemate.task.service.TaskCreationService;
import com.teamplemate.task.service.TaskCreationService.NewTaskCommand;
import jakarta.servlet.Filter;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.ServletContextInitializer;
import org.springframework.boot.web.servlet.ServletContextInitializerBeans;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
@TestPropertySource(properties = "teamplemate.internal.service-token=" + ToolBudgetTest.TOKEN)
class ToolBudgetTest {

    // TaskToolApiTest와 같은 값이면 Spring 테스트 컨텍스트(와 DB 컨테이너)를 함께 쓴다
    static final String TOKEN = "test-internal-service-token";

    private static final long ROOM = 1L;
    private static final long OTHER_ROOM = 2L;
    private static final long ME = 10L;
    private static final long MATE = 11L;
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");
    private static final Instant FAR = Instant.parse("2026-12-20T09:00:00Z");

    // 시드하는 실행 ID
    private static final long RUN = 500L;
    private static final long OTHER_ROOM_RUN = 501L;
    private static final long COMPLAINT_RUN = 502L;
    private static final long MISSING_RUN = 999L;

    // 고충 원문이 섞였다고 가정하는 AI 문장. 고충 처리 실행에서는 어디에도 저장되면 안 된다
    private static final String SECRET = "가짜 원문 조각 XYZ";

    private final JsonMapper json = new JsonMapper();
    private final MockMvc mvc;
    private final JdbcTemplate jdbc;
    private final TaskCreationService creation;
    private final AgentRunService runs;
    private final FakeCurrentMemberPort currentMember;
    private final FakeRoomClockPort clock;
    private final FakeAssigneeCandidatePort candidates;
    private final FakeMilestonePort milestones;
    private final PlatformTransactionManager transactions;

    // 도구 호출 대상이 되는 ROOM의 할 일. 테스트마다 새로 만든다
    private long taskId;

    @Autowired
    ToolBudgetTest(WebApplicationContext context, JdbcTemplate jdbc, TaskCreationService creation,
            AgentRunService runs, FakeCurrentMemberPort currentMember, FakeRoomClockPort clock,
            FakeAssigneeCandidatePort candidates, FakeMilestonePort milestones,
            PlatformTransactionManager transactions) {
        this.transactions = transactions;
        this.mvc = mockMvcWithFilters(context);
        this.jdbc = jdbc;
        this.creation = creation;
        this.runs = runs;
        this.currentMember = currentMember;
        this.clock = clock;
        this.candidates = candidates;
        this.milestones = milestones;
    }

    // 실행 서버처럼 서비스 토큰 필터를 거치는 MockMvc를 만든다(TaskToolApiTest와 같은 방식)
    private static MockMvc mockMvcWithFilters(WebApplicationContext context) {
        DefaultMockMvcBuilder builder = MockMvcBuilders.webAppContextSetup(context);
        for (ServletContextInitializer initializer : new ServletContextInitializerBeans(context)) {
            if (initializer instanceof FilterRegistrationBean<?> registration && registration.isEnabled()) {
                Filter filter = registration.getFilter();
                if (registration.getUrlPatterns().isEmpty()) {
                    builder.addFilters(filter);
                } else {
                    builder.addFilter(filter, registration.getUrlPatterns().toArray(String[]::new));
                }
            }
        }
        return builder.build();
    }

    @BeforeEach
    void reset() {
        jdbc.execute("truncate table agent_steps, agent_runs, task_rubric_links, task_events, task_steps, "
                + "task_assignments, tasks restart identity cascade");
        currentMember.clear();
        clock.clear();
        candidates.clear();
        milestones.clear();
        for (long roomId : new long[] {ROOM, OTHER_ROOM}) {
            clock.setRoomNow(roomId, NOW);
            clock.setRoomZone(roomId, ZoneId.of("Asia/Seoul"));
        }
        candidates.setProfiles(ROOM, List.of(
                new AssigneeProfile(ME, Set.of(), 300, false),
                new AssigneeProfile(MATE, Set.of("ppt"), 600, false)));
        seedRun(RUN, ROOM, "HOURLY");
        seedRun(OTHER_ROOM_RUN, OTHER_ROOM, "HOURLY");
        taskId = createTask();
    }

    // ---------------------------------------------------------------------------
    // AOP 적용과 실행 기록
    // ---------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"list_risky_tasks", "get_task_detail", "rank_assignees", "propose_assignee"})
    @DisplayName("HTTP 도구 호출 한 번은 Aspect를 거쳐 agent_steps에 OK 한 건을 남긴다")
    void everyToolCallIsRecorded(String tool) throws Exception {
        assertThat(status(tool, body(tool, RUN))).isEqualTo(200);

        List<Map<String, Object>> steps = steps(RUN);
        assertThat(steps).hasSize(1);
        assertThat(steps.get(0))
                .containsEntry("tool_name", tool)
                .containsEntry("result_code", "OK")
                // 쓰기 도구는 A101뿐이다
                .containsEntry("is_write", tool.equals("propose_assignee"));
    }

    // 먼저 읽어 둔 실행 객체(JPA 1차 캐시)의 옛 상태로 덮어쓰면 한도 초과(LIMITED) 표시가 사라진다
    @Test
    @DisplayName("같은 트랜잭션에서 먼저 읽은 실행이라도 interrupt는 그사이 저장된 상태를 보고 INVALID_STATE로 거절한다")
    void interruptReadsLatestState() {
        long run = runs.start(ROOM, TriggerType.HOURLY, "stale");

        assertThatThrownBy(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
            runs.requireRun(ROOM, run);
            // 다른 스레드는 다른 DB 연결을 써서 바로 커밋한다
            CompletableFuture.runAsync(
                    () -> jdbc.update("update agent_runs set status = 'LIMITED' where id = ?", run)).join();
            runs.interrupt(run);
        })).isInstanceOf(ApiException.class);

        assertThat(jdbc.queryForObject("select status from agent_runs where id = ?", String.class, run))
                .isEqualTo("LIMITED");
    }

    @Test
    @DisplayName("호출 순번은 실행 안에서 호출 순서대로 커진다")
    void stepSequenceFollowsCallOrder() throws Exception {
        for (String tool : List.of("list_risky_tasks", "get_task_detail", "rank_assignees")) {
            assertThat(status(tool, body(tool, RUN))).isEqualTo(200);
        }

        assertThat(steps(RUN)).extracting(step -> step.get("tool_name"))
                .containsExactly("list_risky_tasks", "get_task_detail", "rank_assignees");
        assertThat(steps(RUN)).extracting(step -> ((Number) step.get("sequence")).intValue())
                .doesNotHaveDuplicates()
                .isSorted();
    }

    @Test
    @DisplayName("ApiException으로 거절된 호출도 오류 코드 이름과 함께 step에 남는다(도구 트랜잭션과 별도)")
    void rejectedCallsAreRecordedWithCode() throws Exception {
        Map<String, Object> missingTask = body("get_task_detail", RUN);
        missingTask.put("taskId", "999999");
        assertThat(status("get_task_detail", missingTask)).isEqualTo(404);

        // 1순위가 아닌 후보에게 제안: 쓰기 트랜잭션은 롤백되지만 기록은 남아야 한다
        Map<String, Object> notTop = body("propose_assignee", RUN);
        notTop.put("memberId", String.valueOf(ME));
        assertThat(status("propose_assignee", notTop)).isEqualTo(409);

        assertThat(steps(RUN)).extracting(step -> step.get("result_code"))
                .containsExactly("RESOURCE_NOT_FOUND", "INVALID_STATE");
        assertThat(count("task_assignments")).isZero();
    }

    @Test
    @DisplayName("ApiException이 아닌 실패는 INTERNAL_ERROR로 step에 남는다")
    void unexpectedFailureIsRecordedAsInternalError() throws Exception {
        // Fake 시계를 비우면 위험도 계산 중 IllegalStateException이 난다
        clock.clear();

        assertThat(status("list_risky_tasks", body("list_risky_tasks", RUN))).isEqualTo(500);

        assertThat(steps(RUN)).extracting(step -> step.get("result_code")).containsExactly("INTERNAL_ERROR");
    }

    // ---------------------------------------------------------------------------
    // 실행 권한 (403 INVALID_RUN_CAPABILITY)
    // ---------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"list_risky_tasks", "get_task_detail", "rank_assignees", "propose_assignee"})
    @DisplayName("없는 runId와 다른 방의 runId는 403이고 도구가 실행되지도 기록되지도 않는다")
    void unknownOrForeignRunRejected(String tool) throws Exception {
        for (long runId : new long[] {MISSING_RUN, OTHER_ROOM_RUN}) {
            assertError(call(tool, body(tool, runId)), 403, "INVALID_RUN_CAPABILITY");
        }

        assertThat(count("agent_steps")).isZero();
        assertThat(count("task_assignments")).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"INTERRUPTED", "SUCCEEDED", "FAILED", "LIMITED"})
    @DisplayName("QUEUED·RUNNING이 아닌 실행은 네 도구 모두 403")
    void closedRunRejected(String runStatus) throws Exception {
        jdbc.update("update agent_runs set status = ? where id = ?", runStatus, RUN);

        for (String tool : List.of("list_risky_tasks", "get_task_detail", "rank_assignees", "propose_assignee")) {
            assertError(call(tool, body(tool, RUN)), 403, "INVALID_RUN_CAPABILITY");
        }

        assertThat(count("agent_steps")).isZero();
        assertThat(count("task_assignments")).isZero();
    }

    @Test
    @DisplayName("RUNNING 상태의 실행은 도구를 부를 수 있다")
    void runningRunAllowed() throws Exception {
        jdbc.update("update agent_runs set status = 'RUNNING' where id = ?", RUN);

        assertThat(status("list_risky_tasks", body("list_risky_tasks", RUN))).isEqualTo(200);
        assertThat(count("agent_steps")).isEqualTo(1);
    }

    // ---------------------------------------------------------------------------
    // 호출 한도 (429 TOOL_BUDGET_EXCEEDED)
    // ---------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"list_risky_tasks", "get_task_detail", "rank_assignees", "propose_assignee"})
    @DisplayName("도구 8회까지 되고 9번째는 429, 실행은 LIMITED가 되어 그 뒤 호출은 403")
    void ninthCallExceedsBudget(String ninthTool) throws Exception {
        for (int i = 0; i < 8; i++) {
            assertThat(status("list_risky_tasks", body("list_risky_tasks", RUN))).isEqualTo(200);
        }

        assertError(call(ninthTool, body(ninthTool, RUN)), 429, "TOOL_BUDGET_EXCEEDED");

        Map<String, Object> run = jdbc.queryForMap("select status, ended_at from agent_runs where id = ?", RUN);
        assertThat(run.get("status")).isEqualTo("LIMITED");
        // 종료 시각은 서버 시계가 아니라 방 시계다
        assertThat(((Timestamp) run.get("ended_at")).toInstant()).isEqualTo(NOW);
        assertThat(count("task_assignments")).isZero();
        assertError(call("list_risky_tasks", body("list_risky_tasks", RUN)), 403, "INVALID_RUN_CAPABILITY");
    }

    @Test
    @DisplayName("거절된 호출도 8회에 포함된다")
    void rejectedCallsConsumeBudget() throws Exception {
        Map<String, Object> missingTask = body("get_task_detail", RUN);
        missingTask.put("taskId", "999999");
        for (int i = 0; i < 8; i++) {
            assertThat(status("get_task_detail", missingTask)).isEqualTo(404);
        }

        assertError(call("list_risky_tasks", body("list_risky_tasks", RUN)), 429, "TOOL_BUDGET_EXCEEDED");
    }

    @Test
    @DisplayName("쓰기 3회까지 되고 4번째 쓰기는 429이며 제안이 만들어지지 않는다")
    void fourthWriteExceedsBudget() throws Exception {
        // 조회를 섞어도 쓰기 횟수는 따로 센다. 전체 호출은 7회째라 8회 한도에는 닿지 않는다
        for (int i = 0; i < 3; i++) {
            assertThat(status("list_risky_tasks", body("list_risky_tasks", RUN))).isEqualTo(200);
        }
        for (int i = 0; i < 3; i++) {
            assertThat(status("propose_assignee", proposal(RUN, createTask()))).isEqualTo(200);
        }
        long fourth = createTask();

        assertError(call("propose_assignee", proposal(RUN, fourth)), 429, "TOOL_BUDGET_EXCEEDED");

        assertThat(count("task_assignments")).isEqualTo(3);
        assertThat(jdbc.queryForObject("select count(*) from task_assignments where task_id = ?",
                Integer.class, fourth)).isZero();
        assertThat(runStatus(RUN)).isEqualTo("LIMITED");
    }

    @Test
    @DisplayName("동시에 12번 불러도 실행 행 잠금으로 정확히 8번만 성공하고 순번이 겹치지 않는다")
    void concurrentCallsNeverExceedBudget() throws Exception {
        int callers = 12;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        // 모든 스레드를 출발선에 세웠다가 한꺼번에 보낸다
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < callers; i++) {
                Callable<Integer> task = () -> {
                    start.await();
                    return status("get_task_detail", body("get_task_detail", RUN));
                };
                futures.add(pool.submit(task));
            }
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> future : futures) {
                statuses.add(future.get());
            }

            assertThat(statuses).filteredOn(code -> code == 200).hasSize(8);
            // 처음 넘긴 호출은 429, 실행이 LIMITED가 된 뒤의 호출은 403이다
            assertThat(statuses).filteredOn(code -> code != 200)
                    .contains(429)
                    .allMatch(code -> code == 429 || code == 403);
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("select count(*) from agent_steps where run_id = ? and result_code = 'OK'",
                Integer.class, RUN)).isEqualTo(8);
    }

    // ---------------------------------------------------------------------------
    // 판단 이유 (reasonSummary)
    // ---------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = {"list_risky_tasks", "get_task_detail", "rank_assignees", "propose_assignee"})
    @DisplayName("reasonSummary는 500자까지 저장되고 501자는 400")
    void reasonSummaryIsLimitedTo500(String tool) throws Exception {
        Map<String, Object> exact = body(tool, RUN);
        exact.put("reasonSummary", "가".repeat(500));
        assertThat(status(tool, exact)).isEqualTo(200);
        // A101은 reason도 함께 오는데 어느 쪽을 저장할지 브리프에 없어, 저장값은 나머지 도구만 확인한다
        if (!tool.equals("propose_assignee")) {
            assertThat(lastReason(RUN)).isEqualTo("가".repeat(500));
        }

        Map<String, Object> tooLong = body(tool, RUN);
        tooLong.put("reasonSummary", "가".repeat(501));
        MockHttpServletResponse response = call(tool, tooLong);
        assertError(response, 400, "VALIDATION_ERROR");
        // 모르는 필드라서가 아니라 길이 제한으로 거절되어야 한다
        assertThat(JsonPath.<List<String>>read(response.getContentAsString(), "$.fieldErrors[*].field"))
                .contains("reasonSummary");
    }

    @ParameterizedTest
    @ValueSource(strings = {"list_risky_tasks", "get_task_detail", "rank_assignees"})
    @DisplayName("reasonSummary가 없거나 비어 있으면 도구의 기본 문장을 저장한다")
    void blankReasonUsesDefaultSentence(String tool) throws Exception {
        for (String reason : new String[] {null, "", "   "}) {
            Map<String, Object> body = body(tool, RUN);
            if (reason != null) {
                body.put("reasonSummary", reason);
            }
            assertThat(status(tool, body)).isEqualTo(200);
        }

        List<String> stored = reasons(RUN);
        assertThat(stored).hasSize(3);
        assertThat(stored.get(0)).isNotBlank();
        // 세 경우 모두 같은 고정 문장이다
        assertThat(stored).containsOnly(stored.get(0));
    }

    @Test
    @DisplayName("propose_assignee는 reasonSummary가 비면 reason을 저장하고 500자로 자른다")
    void proposalUsesReasonTruncated() throws Exception {
        assertThat(status("propose_assignee", proposal(RUN, taskId))).isEqualTo(200);

        Map<String, Object> longReason = proposal(RUN, createTask());
        longReason.put("reason", "나".repeat(600));
        longReason.put("reasonSummary", "  ");
        assertThat(status("propose_assignee", longReason)).isEqualTo(200);

        assertThat(reasons(RUN)).containsExactly("발표 자료 경험", "나".repeat(500));
    }

    @ParameterizedTest
    @ValueSource(strings = {"list_risky_tasks", "get_task_detail", "rank_assignees"})
    @DisplayName("COMPLAINT_BATCH 실행은 AI가 보낸 reasonSummary를 버리고 기본 문장만 저장한다")
    void complaintBatchDiscardsAiSentence(String tool) throws Exception {
        seedRun(COMPLAINT_RUN, ROOM, "COMPLAINT_BATCH");
        // 기본 문장은 문서에 값이 없으므로 이유 없이 부른 일반 실행의 저장값과 비교한다
        assertThat(status(tool, body(tool, RUN))).isEqualTo(200);
        String defaultReason = lastReason(RUN);

        Map<String, Object> body = body(tool, COMPLAINT_RUN);
        body.put("reasonSummary", SECRET);
        assertThat(status(tool, body)).isEqualTo(200);

        assertThat(lastReason(COMPLAINT_RUN)).isEqualTo(defaultReason).doesNotContain(SECRET);
    }

    @Test
    @DisplayName("COMPLAINT_BATCH 실행의 propose_assignee는 reason과 reasonSummary 모두 판단 기록에 남기지 않는다")
    void complaintBatchDiscardsProposalReason() throws Exception {
        seedRun(COMPLAINT_RUN, ROOM, "COMPLAINT_BATCH");
        Map<String, Object> body = proposal(COMPLAINT_RUN, taskId);
        body.put("reason", SECRET);
        body.put("reasonSummary", SECRET);

        // 비공개 실행은 할 일을 바꿀 수 없어 403이다. 거절된 호출의 기록에도 원문이 남으면 안 된다
        assertThat(status("propose_assignee", body)).isEqualTo(403);

        assertThat(lastReason(COMPLAINT_RUN)).isNotBlank().doesNotContain(SECRET);
    }

    // ---------------------------------------------------------------------------
    // 실행 시작과 기록 완료
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("start는 같은 방·트리거·키면 기존 실행 ID를 돌려주고, 다르면 새 실행을 만든다")
    void startIsIdempotentPerTriggerKey() throws Exception {
        // 시드가 ID를 직접 지정했으므로 자동 증가 값이 겹치지 않게 뒤로 옮긴다
        jdbc.execute("alter table agent_runs alter column id restart with 1000");

        long first = runs.start(ROOM, TriggerType.HOURLY, "2026-12-14T09");

        assertThat(runs.start(ROOM, TriggerType.HOURLY, "2026-12-14T09")).isEqualTo(first);
        assertThat(runs.start(ROOM, TriggerType.HOURLY, "2026-12-14T10")).isNotEqualTo(first);
        assertThat(runs.start(ROOM, TriggerType.REPLY, "2026-12-14T09")).isNotEqualTo(first);
        assertThat(runs.start(OTHER_ROOM, TriggerType.HOURLY, "2026-12-14T09")).isNotEqualTo(first);
        assertThat(jdbc.queryForObject("select count(*) from agent_runs where room_id = ? and trigger_kind = "
                + "'HOURLY' and trigger_key = '2026-12-14T09'", Integer.class, ROOM)).isEqualTo(1);
        // 새로 만든 실행으로 바로 도구를 부를 수 있다
        assertThat(status("list_risky_tasks", body("list_risky_tasks", first))).isEqualTo(200);
    }

    @Test
    @DisplayName("AgentStep.complete는 IN_PROGRESS일 때만 되고, 이미 끝난 기록은 덮어쓰지 못한다")
    void stepCompletesOnlyOnce() {
        AgentStep step = AgentStep.reserve(RUN, 1, "list_risky_tasks", "이유", false);
        step.complete("OK");

        assertThatThrownBy(() -> step.complete("INTERNAL_ERROR")).isInstanceOf(RuntimeException.class);
        assertThat(step.getResultCode()).isEqualTo("OK");
    }

    // ---------------------------------------------------------------------------
    // 준비용 도우미
    // ---------------------------------------------------------------------------

    private void seedRun(long id, long roomId, String trigger) {
        // 고충 처리 실행은 비공개(제보자 소유)이고 체크포인트도 방 공개 실행과 분리한다
        boolean complaint = trigger.equals("COMPLAINT_BATCH");
        jdbc.update("insert into agent_runs (id, room_id, trigger_kind, trigger_key, status, visibility, "
                        + "private_member_id, checkpoint_thread_id, created_at, updated_at) "
                        + "overriding system value values (?, ?, ?, ?, 'QUEUED', ?, ?, ?, now(), now())",
                id, roomId, trigger, "seed-" + id, complaint ? "PRIVATE" : "TEAM", complaint ? ME : null,
                "room-" + roomId + (complaint ? "-member-" + ME : ""));
    }

    private long createTask() {
        return creation.createManual(ROOM, ME, new NewTaskCommand("발표 자료 만들기", null, FAR, null,
                List.of("ppt"), 90, List.of("목차 잡기", "초안"), List.of(), null));
    }

    // 도구별로 정상 호출이 되는 본문. 방은 항상 ROOM이고 실행 ID만 바꾼다
    private Map<String, Object> body(String tool, long runId) {
        if (tool.equals("propose_assignee")) {
            return proposal(runId, taskId);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runId", String.valueOf(runId));
        body.put("roomId", String.valueOf(ROOM));
        if (!tool.equals("list_risky_tasks")) {
            body.put("taskId", String.valueOf(taskId));
        }
        return body;
    }

    private static Map<String, Object> proposal(long runId, long targetTaskId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runId", String.valueOf(runId));
        body.put("roomId", String.valueOf(ROOM));
        body.put("taskId", String.valueOf(targetTaskId));
        body.put("memberId", String.valueOf(MATE));
        body.put("reason", "발표 자료 경험");
        return body;
    }

    private MockHttpServletResponse call(String tool, Map<String, Object> body) throws Exception {
        return mvc.perform(post("/internal/v1/tools/{name}", tool)
                        .header("Authorization", "Bearer " + TOKEN)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(body)))
                .andReturn().getResponse();
    }

    private int status(String tool, Map<String, Object> body) throws Exception {
        return call(tool, body).getStatus();
    }

    private static void assertError(MockHttpServletResponse response, int status, String code) throws Exception {
        assertThat(response.getStatus()).isEqualTo(status);
        assertThat(JsonPath.<String>read(response.getContentAsString(), "$.code")).isEqualTo(code);
    }

    private List<Map<String, Object>> steps(long runId) {
        return jdbc.queryForList("select * from agent_steps where run_id = ? order by sequence", runId);
    }

    private List<String> reasons(long runId) {
        return steps(runId).stream().map(step -> (String) step.get("reason_summary")).toList();
    }

    private String lastReason(long runId) {
        List<String> all = reasons(runId);
        assertThat(all).as("실행 %d의 도구 호출 기록", runId).isNotEmpty();
        return all.get(all.size() - 1);
    }

    private String runStatus(long runId) {
        return jdbc.queryForObject("select status from agent_runs where id = ?", String.class, runId);
    }

    private int count(String table) {
        return jdbc.queryForObject("select count(*) from " + table, Integer.class);
    }
}
