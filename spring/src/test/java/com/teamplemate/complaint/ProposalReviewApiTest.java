/*
 * 규칙 초안의 독립 검토(A107)의 수용 기준을 고정하는 통합 테스트(이슈 #30 작업 6).
 * 기준: task-6-brief, API 명세 A107과 6절, openapi ProposalKey·ReviewResult, ai/app/schemas/review.py,
 *       PRD F-20, CLAUDE.md 7절(검토 통과 기록 없는 게시 금지, 도구 8회, 원문 비노출).
 * 추가 결정: (1) failureReasons는 세 값만 받고 그 밖의 값은 저장하지 않고 503
 *           (2) 요청은 선택 필드 reasonSummary를 받는다
 *           (3) runId를 검증하고(COMPLAINT_BATCH·HOURLY), 고충 제안은 실행의 주인이 제보자여야 한다
 *
 * 두 부분으로 나뉜다.
 *   - API: AI는 FakeReviewGatewayPort, A 도메인(출석, 팀원 이름)은 Fake다. 초안은 실제 A106으로 만든다.
 *   - HTTP 어댑터: 컨텍스트에서 구체 클래스를 꺼내 이 PC 안의 스텁 서버(JDK HttpServer)에 붙인다.
 * 네트워크 밖으로는 나가지 않는다. 문구와 이름은 모두 시험용 가짜 값이다(CLAUDE.md 2절).
 */
package com.teamplemate.complaint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.jayway.jsonpath.JsonPath;
import com.sun.net.httpserver.HttpServer;
import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.agentrun.service.TriggerType;
import com.teamplemate.complaint.port.FakeAttendancePort;
import com.teamplemate.complaint.port.FakeMemberNamePort;
import com.teamplemate.complaint.port.FakeReviewGatewayPort;
import com.teamplemate.complaint.port.HttpReviewGatewayAdapter;
import com.teamplemate.complaint.port.ReviewGatewayPort.Verdict;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.task.service.TaskCreationService;
import com.teamplemate.task.service.TaskCreationService.NewTaskCommand;
import jakarta.servlet.Filter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.ServletContextInitializer;
import org.springframework.boot.web.servlet.ServletContextInitializerBeans;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
@ExtendWith(OutputCaptureExtension.class)
class ProposalReviewApiTest {

    private static final String TOKEN = "test-internal-service-token";

    private static final long ROOM = 1L;
    private static final long OTHER_ROOM = 2L;
    private static final long ME = 10L;
    private static final long MATE = 11L;
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");
    private static final String PROPOSALS = "/internal/v1/rule-proposals";
    private static final String NAME = "시험팀원가";
    private static final String TEXT = "회의에 늦을 때는 10분 전에 팀 대화에 알리기";
    private static final List<String> OPTIONS = List.of("찬성", "반대");
    private static final String EVIDENCE = "최근 2주 회의 지각 2회";
    private static final String REASON_MARKER = "secret-reason-41c7";

    // AI 서버 대신 요청을 받아 적고 정해 둔 응답을 돌려주는 스텁. 컨텍스트가 주소를 읽기 전에 떠 있어야 한다
    private static final HttpServer AI_STUB = startStub();
    private static final List<Received> RECEIVED_REQUESTS = new ArrayList<>();
    private static final String PASS_BODY = "{\"passed\":true,\"failureReasons\":[],"
            + "\"modelId\":\"test-model\",\"promptVersion\":\"review.v1\"}";
    private static volatile int stubStatus = 200;
    private static volatile String stubBody = PASS_BODY;

    private record Received(String method, String path, String authorization, String contentType, String body) {}

    @DynamicPropertySource
    static void aiServer(DynamicPropertyRegistry registry) {
        registry.add("AI_BASE_URL", () -> "http://127.0.0.1:" + AI_STUB.getAddress().getPort());
        registry.add("SPRING_SERVICE_TOKEN", () -> TOKEN);
    }

    private final JsonMapper json = new JsonMapper();
    private final MockMvc mvc;
    private final WebApplicationContext context;
    private final JdbcTemplate jdbc;
    private final AgentRunService runs;
    private final TaskCreationService creation;
    private final FakeRoomClockPort clock;
    private final FakeMemberNamePort names;
    private final FakeAttendancePort attendance;
    private final FakeReviewGatewayPort gateway;

    @Autowired
    ProposalReviewApiTest(WebApplicationContext context, JdbcTemplate jdbc, AgentRunService runs,
            TaskCreationService creation, FakeRoomClockPort clock, FakeMemberNamePort names,
            FakeAttendancePort attendance, FakeReviewGatewayPort gateway) {
        this.context = context;
        this.mvc = mockMvcWithFilters(context);
        this.jdbc = jdbc;
        this.runs = runs;
        this.creation = creation;
        this.clock = clock;
        this.names = names;
        this.attendance = attendance;
        this.gateway = gateway;
    }

    // 실행 서버처럼 등록된 필터(서비스 토큰 등)를 거치는 MockMvc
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
        jdbc.execute("truncate table proposal_approvals, proposal_reviews, complaints, rule_proposals, followups, "
                + "messages, agent_steps, agent_runs, task_rubric_links, task_events, task_steps, task_assignments, "
                + "tasks restart identity cascade");
        clock.clear();
        names.clear();
        attendance.clear();
        gateway.clear();
        for (long roomId : new long[] {ROOM, OTHER_ROOM}) {
            clock.setRoomNow(roomId, NOW);
            clock.setRoomZone(roomId, ZoneId.of("Asia/Seoul"));
            names.setNames(roomId, List.of(NAME));
        }
        attendance.setLate(ROOM, 2);
        RECEIVED_REQUESTS.clear();
        stubStatus = 200;
        stubBody = PASS_BODY;
    }

    // ---------------------------------------------------------------------------
    // 통과와 실패의 저장
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("통과하면 200 {passed, failureReasons}만 응답하고, 검토 기록과 REVIEW_PASSED를 저장한다")
    void passIsStored() throws Exception {
        Draft draft = complaintDraft();

        MockHttpServletResponse response = review(draft);

        assertThat(response.getStatus()).isEqualTo(200);
        Map<String, Object> body = JsonPath.read(text(response), "$");
        assertThat(body).containsOnlyKeys("passed", "failureReasons");
        assertThat(body).containsEntry("passed", true).containsEntry("failureReasons", List.of());

        Map<String, Object> saved = jdbc.queryForMap("select proposal_id, proposal_version, content_hash, attempt, "
                + "passed, failure_reasons::text as reasons, review_run_key from proposal_reviews");
        assertThat(saved).containsEntry("proposal_id", draft.proposalId()).containsEntry("proposal_version", 1)
                .containsEntry("content_hash", draft.hash()).containsEntry("attempt", 0)
                .containsEntry("passed", true).containsEntry("reasons", "[]")
                .containsEntry("review_run_key", "proposal-" + draft.proposalId() + "-v1-a0");
        assertThat(proposalStatus()).isEqualTo("REVIEW_PASSED");
        assertThat(complaintStatus()).isEqualTo("REVIEWING");
        // 검토는 팀에 아무것도 보여 주지 않는다
        assertThat(count("messages where visibility = 'TEAM'")).isZero();
    }

    @Test
    @DisplayName("게이트웨이에는 방·제안·버전·문구·선택지·팀원 이름·근거 문장을 트랜잭션 밖에서 넘긴다")
    void gatewayReceivesDraftOutsideTransaction() throws Exception {
        Draft draft = complaintDraft();

        assertThat(review(draft).getStatus()).isEqualTo(200);

        assertThat(gateway.calls()).containsExactly(new FakeReviewGatewayPort.Call(ROOM, draft.proposalId(), 1, TEXT,
                OPTIONS, List.of(NAME), List.of(EVIDENCE), false));
    }

    @Test
    @DisplayName("1번째 실패는 200과 사유를 돌려주고 실패 기록과 REVIEW_FAILED를 저장한다")
    void failureIsStored() throws Exception {
        Draft draft = complaintDraft();
        gateway.reject("REPORTER_INFERENCE", "TARGETING", "EVIDENCE_MISMATCH");

        MockHttpServletResponse response = review(draft);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(JsonPath.<Boolean>read(text(response), "$.passed")).isFalse();
        assertThat(JsonPath.<List<String>>read(text(response), "$.failureReasons"))
                .containsExactly("REPORTER_INFERENCE", "TARGETING", "EVIDENCE_MISMATCH");
        assertThat(count("proposal_reviews where not passed and attempt = 0 and failure_reasons = "
                + "'[\"REPORTER_INFERENCE\",\"TARGETING\",\"EVIDENCE_MISMATCH\"]'::jsonb")).isOne();
        assertThat(proposalStatus()).isEqualTo("REVIEW_FAILED");
        assertThat(complaintStatus()).isEqualTo("REVIEWING");
    }

    @Test
    @DisplayName("재작성 뒤 3번째 실패면 HELD가 되고(attempt 0·1·2), 그 뒤 A106 재작성은 409다")
    void thirdFailureHoldsProposal() throws Exception {
        long complaint = complaint(ME);
        long run = complaintRun(complaint, ME);
        gateway.reject("TARGETING");

        for (int version = 1; version <= 3; version++) {
            Draft draft = propose(run, complaint);
            assertThat(draft.version()).isEqualTo(version);
            assertThat(review(draft).getStatus()).isEqualTo(200);
            assertThat(proposalStatus()).isEqualTo(version < 3 ? "REVIEW_FAILED" : "HELD");
        }

        assertThat(jdbc.queryForList("select review_run_key from proposal_reviews order by id", String.class))
                .containsExactly("proposal-1-v1-a0", "proposal-1-v2-a1", "proposal-1-v3-a2");
        assertError(call(PROPOSALS, draftBody(run, complaint)), 409, "INVALID_STATE");
        assertThat(count("rule_proposals where version = 3 and status = 'HELD'")).isOne();
        // 고충은 REVIEWING에 남는다
        assertThat(complaintStatus()).isEqualTo("REVIEWING");
    }

    @Test
    @DisplayName("한 번 실패한 뒤 재작성한 초안이 통과하면 attempt 1로 저장하고 REVIEW_PASSED가 된다")
    void passAfterRewrite() throws Exception {
        long complaint = complaint(ME);
        long run = complaintRun(complaint, ME);
        gateway.reject("TARGETING");
        assertThat(review(propose(run, complaint)).getStatus()).isEqualTo(200);
        gateway.pass();

        assertThat(review(propose(run, complaint)).getStatus()).isEqualTo(200);

        assertThat(count("proposal_reviews where passed and attempt = 1 and proposal_version = 2")).isOne();
        assertThat(proposalStatus()).isEqualTo("REVIEW_PASSED");
    }

    @Test
    @DisplayName("데이터 패턴 제안은 팀 실행(HOURLY)으로 검토할 수 있다")
    void dataPatternReviewedByTeamRun() throws Exception {
        overdueTask();
        overdueTask();
        long run = runs.start(ROOM, TriggerType.HOURLY, "hourly-data");
        Map<String, Object> body = draftBody(run, null);
        Draft draft = saved(run, call(PROPOSALS, body));

        assertThat(review(draft).getStatus()).isEqualTo(200);

        assertThat(proposalStatus()).isEqualTo("REVIEW_PASSED");
        assertThat(gateway.calls().getFirst().evidence()).containsExactly("마감이 지난 할 일 2건");
    }

    // 비공개 실행이 데이터 패턴 제안을 검토하면 그 실행이 열린 사실(고충 처리 중)과 제안이 연결되어 드러난다(A106과 같은 규칙)
    @Test
    @DisplayName("데이터 패턴 제안은 비공개(PRIVATE) 실행으로 검토할 수 없다(403)")
    void dataPatternNotReviewedByPrivateRun() throws Exception {
        overdueTask();
        overdueTask();
        long team = runs.start(ROOM, TriggerType.HOURLY, "hourly-data-private");
        Draft draft = saved(team, call(PROPOSALS, draftBody(team, null)));
        long mate = runs.startPrivate(ROOM, TriggerType.COMPLAINT_BATCH, "mate-data-run", MATE);
        long mine = runs.startPrivate(ROOM, TriggerType.HOURLY, "mine-data-run", ME);

        assertThat(review(draft.withRun(mate)).getStatus()).isEqualTo(403);
        assertThat(review(draft.withRun(mine)).getStatus()).isEqualTo(403);

        assertThat(gateway.calls()).isEmpty();
        assertNothingReviewed();
    }

    // ---------------------------------------------------------------------------
    // 같은 버전의 재요청
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("이미 검토한 버전은 저장된 결과를 돌려주고 게이트웨이를 다시 부르지 않는다")
    void sameVersionReturnsStoredResult() throws Exception {
        Draft draft = complaintDraft();
        gateway.reject("EVIDENCE_MISMATCH");
        assertThat(review(draft).getStatus()).isEqualTo(200);
        gateway.pass();

        MockHttpServletResponse again = review(draft);

        assertThat(again.getStatus()).isEqualTo(200);
        assertThat(JsonPath.<Boolean>read(text(again), "$.passed")).isFalse();
        assertThat(JsonPath.<List<String>>read(text(again), "$.failureReasons"))
                .containsExactly("EVIDENCE_MISMATCH");
        assertThat(gateway.calls()).hasSize(1);
        assertThat(count("proposal_reviews")).isOne();
        assertThat(proposalStatus()).isEqualTo("REVIEW_FAILED");
    }

    @Test
    @DisplayName("검토하는 동안 같은 버전의 결과가 먼저 저장되면 그 결과를 돌려주고 기록을 늘리지 않는다")
    void concurrentReviewKeepsFirstResult() throws Exception {
        Draft draft = complaintDraft();
        gateway.duringCall(() -> {
            jdbc.update("insert into proposal_reviews (proposal_id, proposal_version, content_hash, attempt, passed, "
                    + "failure_reasons, review_run_key, created_at, updated_at) "
                    + "values (?, 1, ?, 0, false, '[\"TARGETING\"]'::jsonb, ?, now(), now())",
                    draft.proposalId(), draft.hash(), "proposal-" + draft.proposalId() + "-v1-a0");
            jdbc.update("update rule_proposals set status = 'REVIEW_FAILED'");
        });

        MockHttpServletResponse response = review(draft);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(JsonPath.<Boolean>read(text(response), "$.passed")).isFalse();
        assertThat(count("proposal_reviews")).isOne();
        assertThat(proposalStatus()).isEqualTo("REVIEW_FAILED");
    }

    // ---------------------------------------------------------------------------
    // 버전·해시
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("요청의 버전이나 해시가 지금 초안과 다르면 409 APPROVAL_VERSION_MISMATCH이고 게이트웨이를 부르지 않는다")
    void staleKeyRejected() throws Exception {
        Draft draft = complaintDraft();

        assertError(review(with(key(draft), "version", 2), draft), 409, "APPROVAL_VERSION_MISMATCH");
        assertError(review(with(key(draft), "contentHash", "0".repeat(64)), draft), 409,
                "APPROVAL_VERSION_MISMATCH");

        assertThat(gateway.calls()).isEmpty();
        assertNothingReviewed();
    }

    @Test
    @DisplayName("재작성한 뒤에는 검토한 적 있는 예전 버전의 요청도 409다")
    void oldVersionAfterRewriteRejected() throws Exception {
        long complaint = complaint(ME);
        long run = complaintRun(complaint, ME);
        Draft first = propose(run, complaint);
        gateway.reject("TARGETING");
        assertThat(review(first).getStatus()).isEqualTo(200);
        propose(run, complaint);

        assertError(review(first), 409, "APPROVAL_VERSION_MISMATCH");

        assertThat(gateway.calls()).hasSize(1);
        assertThat(count("proposal_reviews")).isOne();
    }

    @Test
    @DisplayName("검토하는 동안 버전이 바뀌면 409이고 통과를 기록하지 않는다")
    void versionChangedDuringReview() throws Exception {
        Draft draft = complaintDraft();
        gateway.duringCall(() -> jdbc.update("update rule_proposals set version = 2, content_hash = ?",
                "1".repeat(64)));

        assertError(review(draft), 409, "APPROVAL_VERSION_MISMATCH");

        assertThat(gateway.calls()).hasSize(1);
        assertNothingReviewed();
    }

    @Test
    @DisplayName("검토하는 동안 해시만 바뀌어도 409이고 통과를 기록하지 않는다")
    void hashChangedDuringReview() throws Exception {
        Draft draft = complaintDraft();
        gateway.duringCall(() -> jdbc.update("update rule_proposals set content_hash = ?", "1".repeat(64)));

        assertError(review(draft), 409, "APPROVAL_VERSION_MISMATCH");

        assertThat(gateway.calls()).hasSize(1);
        assertNothingReviewed();
    }

    // 위 두 테스트는 SQL로 바꾼 것이고, 여기서는 실제 A106 다시 쓰기가 검토 중에 끼어든다
    @Test
    @DisplayName("검토하는 동안 쓴 실행이 초안을 다시 쓰면 옛 검토 결과는 409이고 새 초안에 저장되지 않는다")
    void draftRewrittenDuringReview() throws Exception {
        long complaint = complaint(ME);
        long run = complaintRun(complaint, ME);
        Draft first = propose(run, complaint);
        gateway.duringCall(() -> {
            try {
                // 문구가 같아 해시가 같아도 version이 달라 옛 결과는 버려진다
                assertThat(propose(run, complaint).version()).isEqualTo(2);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        assertError(review(first), 409, "APPROVAL_VERSION_MISMATCH");

        assertNothingReviewed();
        assertThat(count("rule_proposals where version = 2")).isOne();
    }

    // ---------------------------------------------------------------------------
    // 외부 의존성 실패
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("게이트웨이가 실패하면 503이고 아무것도 저장하지 않으며, 다시 요청하면 attempt 0으로 검토한다")
    void gatewayFailure() throws Exception {
        Draft draft = complaintDraft();
        gateway.fail(new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE));

        assertError(review(draft), 503, "DEPENDENCY_UNAVAILABLE");
        assertNothingReviewed();

        gateway.pass();
        assertThat(review(draft).getStatus()).isEqualTo(200);
        assertThat(count("proposal_reviews where attempt = 0 and passed")).isOne();
    }

    @Test
    @DisplayName("계약에 없는 failureReasons 값이 하나라도 오면 503이고 아무것도 저장하지 않는다")
    void unknownFailureReason() throws Exception {
        Draft draft = complaintDraft();

        for (String[] reasons : new String[][] {{"OTHER"}, {"TARGETING", "targeting"}, {""}}) {
            gateway.reject(reasons);
            assertError(review(draft), 503, "DEPENDENCY_UNAVAILABLE");
        }

        assertNothingReviewed();
    }

    @Test
    @DisplayName("팀원 이름 목록을 읽지 못하면 503이고 게이트웨이를 부르지 않는다")
    void memberNamesUnavailable() throws Exception {
        Draft draft = complaintDraft();
        names.makeUnavailable();

        assertError(review(draft), 503, "DEPENDENCY_UNAVAILABLE");

        assertThat(gateway.calls()).isEmpty();
        assertNothingReviewed();
    }

    // ---------------------------------------------------------------------------
    // 권한과 요청 검증
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("고충 제안은 제보자 소유가 아닌 실행(다른 팀원의 비공개 실행, 팀 실행)으로 검토하면 403이다")
    void onlyReporterRun() throws Exception {
        Draft draft = complaintDraft();
        long mates = runs.startPrivate(ROOM, TriggerType.COMPLAINT_BATCH, "mate-run", MATE);
        long team = runs.start(ROOM, TriggerType.HOURLY, "team-run");

        assertThat(review(draft.withRun(mates)).getStatus()).isEqualTo(403);
        assertThat(review(draft.withRun(team)).getStatus()).isEqualTo(403);

        assertThat(gateway.calls()).isEmpty();
        assertNothingReviewed();
    }

    @Test
    @DisplayName("COMPLAINT_BATCH·HOURLY가 아닌 실행은 403이고, 제보자의 HOURLY 실행은 검토한다")
    void triggerRestricted() throws Exception {
        Draft draft = complaintDraft();
        for (TriggerType trigger : TriggerType.values()) {
            if (trigger == TriggerType.COMPLAINT_BATCH || trigger == TriggerType.HOURLY) {
                continue;
            }
            long run = runs.startPrivate(ROOM, trigger, "trigger-" + trigger, ME);
            assertThat(review(draft.withRun(run)).getStatus()).as("%s", trigger).isEqualTo(403);
        }
        assertThat(gateway.calls()).isEmpty();
        assertNothingReviewed();

        long hourly = runs.startPrivate(ROOM, TriggerType.HOURLY, "hourly-me", ME);
        assertThat(review(draft.withRun(hourly)).getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("없는 실행·다른 방 실행·멈춘 실행은 403, 서비스 토큰이 없으면 401")
    void capabilityRequired() throws Exception {
        Draft draft = complaintDraft();
        long otherRoomRun = runs.startPrivate(OTHER_ROOM, TriggerType.COMPLAINT_BATCH, "other", ME);

        assertError(review(draft.withRun(999_999L)), 403, "INVALID_RUN_CAPABILITY");
        assertError(review(draft.withRun(otherRoomRun)), 403, "INVALID_RUN_CAPABILITY");
        runs.interrupt(draft.runId());
        assertError(review(draft), 403, "INVALID_RUN_CAPABILITY");
        assertError(perform(post(reviewUrl(draft.proposalId())).header("Idempotency-Key", "k")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(key(draft)))), 401, "UNAUTHENTICATED");

        assertThat(gateway.calls()).isEmpty();
        assertNothingReviewed();
    }

    @Test
    @DisplayName("없는 제안과 다른 방의 제안은 404")
    void proposalOfOtherRoomNotFound() throws Exception {
        Draft draft = complaintDraft();
        long otherRoomRun = runs.startPrivate(OTHER_ROOM, TriggerType.COMPLAINT_BATCH, "other", ME);
        Map<String, Object> otherRoom = with(key(draft.withRun(otherRoomRun)), "roomId", String.valueOf(OTHER_ROOM));
        Draft missing = new Draft(999_999L, 1, draft.hash(), draft.runId());

        assertError(review(otherRoom, draft), 404, "RESOURCE_NOT_FOUND");
        assertError(review(missing), 404, "RESOURCE_NOT_FOUND");

        assertThat(gateway.calls()).isEmpty();
        assertNothingReviewed();
    }

    @Test
    @DisplayName("passed 같은 미정의 필드, 필수 필드 누락, version 0, 멱등키 누락은 400 VALIDATION_ERROR")
    void invalidRequestRejected() throws Exception {
        Draft draft = complaintDraft();

        // 매니저가 판정 결과를 직접 제출할 수 없다
        assertError(review(with(key(draft), "passed", true), draft), 400, "VALIDATION_ERROR");
        assertError(review(with(key(draft), "version", 0), draft), 400, "VALIDATION_ERROR");
        for (String field : new String[] {"roomId", "runId", "proposalId", "version", "contentHash"}) {
            Map<String, Object> body = key(draft);
            body.remove(field);
            assertThat(review(body, draft).getStatus()).as(field).isEqualTo(400);
        }
        assertError(perform(post(reviewUrl(draft.proposalId())).header("Authorization", "Bearer " + TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(key(draft)))), 400, "VALIDATION_ERROR");

        assertThat(gateway.calls()).isEmpty();
        assertNothingReviewed();
    }

    // ---------------------------------------------------------------------------
    // 도구 한도와 판단 기록
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("review_proposal은 읽기 도구로 기록되고, 고충 처리 실행에서는 reasonSummary를 남기지 않는다")
    void recordedAsReadTool() throws Exception {
        Draft draft = complaintDraft();

        assertThat(review(with(key(draft), "reasonSummary", REASON_MARKER), draft).getStatus()).isEqualTo(200);

        assertThat(count("agent_steps where tool_name = 'review_proposal' and not is_write and result_code = 'OK'"))
                .isOne();
        assertThat(count("agent_steps where reason_summary like '%" + REASON_MARKER + "%'")).isZero();
    }

    @Test
    @DisplayName("review_proposal 호출은 8회 한도에 포함되어 9번째는 429이고 게이트웨이를 부르지 않는다")
    void countsTowardToolBudget() throws Exception {
        Draft draft = complaintDraft();
        for (int i = 0; i < 8; i++) {
            assertThat(review(draft).getStatus()).as("%d번째", i + 1).isEqualTo(200);
        }

        assertError(review(draft), 429, "TOOL_BUDGET_EXCEEDED");

        assertThat(gateway.calls()).hasSize(1);
        assertThat(count("agent_steps where tool_name = 'review_proposal'")).isEqualTo(8);
    }

    @Test
    @DisplayName("review_proposal은 쓰기 3회를 다 쓴 실행에서도 호출할 수 있다")
    void doesNotNeedWriteBudget() throws Exception {
        Draft draft = complaintDraft();
        for (int i = 0; i < 3; i++) {
            assertThat(call("/internal/v1/tools/send_private_message", Map.of("roomId", String.valueOf(ROOM),
                    "runId", String.valueOf(draft.runId()), "text", "확인 중이에요.")).getStatus()).isEqualTo(200);
        }

        assertThat(review(draft).getStatus()).isEqualTo(200);
    }

    // ---------------------------------------------------------------------------
    // HTTP 어댑터
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("어댑터는 /internal/v1/reviews에 서비스 토큰과 ReviewRequest 모양의 JSON을 POST하고 200 응답을 읽는다")
    void adapterSendsContractRequest() {
        stubBody = "{\"passed\":false,\"failureReasons\":[\"TARGETING\"],"
                + "\"modelId\":\"test-model\",\"promptVersion\":\"review.v1\"}";

        Verdict verdict = adapter().review(ROOM, 5L, 2, TEXT, OPTIONS, List.of(NAME), List.of(EVIDENCE));

        assertThat(verdict).isEqualTo(new Verdict(false, List.of("TARGETING")));
        assertThat(RECEIVED_REQUESTS).singleElement().satisfies(request -> {
            assertThat(request.method()).isEqualTo("POST");
            assertThat(request.path()).isEqualTo("/internal/v1/reviews");
            assertThat(request.authorization()).isEqualTo("Bearer " + TOKEN);
            assertThat(request.contentType()).startsWith("application/json");
            Map<String, Object> body = JsonPath.read(request.body(), "$");
            // ai/app/schemas/review.py는 정의하지 않은 필드를 거절한다
            assertThat(body).containsOnlyKeys("roomId", "proposalId", "proposalVersion", "text", "options",
                    "memberNames", "evidence");
            assertThat(body).containsEntry("roomId", "1").containsEntry("proposalId", "5")
                    .containsEntry("proposalVersion", 2).containsEntry("text", TEXT).containsEntry("options", OPTIONS)
                    .containsEntry("memberNames", List.of(NAME)).containsEntry("evidence", List.of(EVIDENCE));
        });
    }

    @Test
    @DisplayName("AI 서버가 200이 아니면(202·401·422·500·503) 본문이 통과여도 DEPENDENCY_UNAVAILABLE")
    void adapterRejectsNonOkStatus() {
        for (int status : new int[] {202, 401, 422, 500, 503}) {
            stubStatus = status;

            assertUnavailable(String.valueOf(status));
        }
    }

    @Test
    @DisplayName("200이어도 본문이 비었거나 읽을 수 없거나 passed·failureReasons가 빠지면 DEPENDENCY_UNAVAILABLE")
    void adapterRejectsUnreadableBody() {
        for (String body : new String[] {"", "not-json", "{}", "{\"failureReasons\":[]}", "{\"passed\":true}"}) {
            stubBody = body;

            assertUnavailable(body);
        }
    }

    @Test
    @DisplayName("spring.web DEBUG 로그를 켜도 초안 문구·선택지·팀원 이름·근거가 로그에 남지 않는다")
    void debugLogHidesDraftAndEvidence(CapturedOutput output) {
        List<String> markers = List.of("secret-text-1a2b", "secret-option-3c4d", "secret-name-5e6f",
                "secret-evidence-7a8b");
        LoggingSystem logging = LoggingSystem.get(getClass().getClassLoader());
        logging.setLogLevel("org.springframework.web", LogLevel.DEBUG);
        try {
            assertThat(adapter().review(ROOM, 5L, 1, markers.get(0), List.of(markers.get(1), "반대"),
                    List.of(markers.get(2)), List.of(markers.get(3))).passed()).isTrue();
        } finally {
            // null: 설정 파일의 값으로 되돌린다
            logging.setLogLevel("org.springframework.web", null);
        }

        // 디버그 로그가 실제로 켜졌는지 먼저 확인한다. 꺼져 있으면 아래 검사는 아무것도 확인하지 못한다
        assertThat(output.getAll()).contains("DefaultRestClient");
        assertThat(output.getAll()).doesNotContain(markers);
    }

    // ---------------------------------------------------------------------------
    // 준비·도우미
    // ---------------------------------------------------------------------------

    /** A106이 저장한 초안을 가리키는 값과 그 초안을 다루는 실행. */
    private record Draft(long proposalId, int version, String hash, long runId) {
        Draft withRun(long other) {
            return new Draft(proposalId, version, hash, other);
        }
    }

    private HttpReviewGatewayAdapter adapter() {
        return context.getBean(HttpReviewGatewayAdapter.class);
    }

    private void assertUnavailable(String description) {
        assertThatThrownBy(() -> adapter().review(ROOM, 5L, 1, TEXT, OPTIONS, List.of(NAME), List.of(EVIDENCE)))
                .as(description)
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE));
    }

    // 원문 PRIVATE 메시지와 분류(지각)까지 끝난 RECEIVED 고충
    private long complaint(long reporter) {
        long messageId = jdbc.queryForObject("insert into messages (room_id, sequence, visibility, "
                + "private_member_id, sender_member_id, sender_kind, kind, body, created_at, updated_at) "
                + "values (?, (select coalesce(max(sequence), 0) + 1 from messages where room_id = ?), 'PRIVATE', ?, "
                + "?, 'MEMBER', 'CHAT', '시험용 원문', now(), now()) returning id",
                Long.class, ROOM, ROOM, reporter, reporter);
        return jdbc.queryForObject("insert into complaints (room_id, reporter_member_id, source_message_id, "
                + "category, summary, status, created_at, updated_at) "
                + "values (?, ?, ?, 'ATTENDANCE', '시험용 요약', 'RECEIVED', now(), now()) returning id",
                Long.class, ROOM, reporter, messageId);
    }

    private long complaintRun(long complaintId, long reporter) {
        return runs.startPrivate(ROOM, TriggerType.COMPLAINT_BATCH, "complaint-" + complaintId, reporter);
    }

    private Draft complaintDraft() throws Exception {
        long complaint = complaint(ME);
        return propose(complaintRun(complaint, ME), complaint);
    }

    private Draft propose(long runId, long complaintId) throws Exception {
        return saved(runId, call(PROPOSALS, draftBody(runId, complaintId)));
    }

    private Draft saved(long runId, MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).as("A106 초안 저장").isEqualTo(201);
        String body = text(response);
        return new Draft(Long.parseLong(JsonPath.<String>read(body, "$.id")),
                JsonPath.<Integer>read(body, "$.version"), JsonPath.read(body, "$.contentHash"), runId);
    }

    // complaintId가 null이면 데이터 패턴 초안
    private Map<String, Object> draftBody(long runId, Long complaintId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("roomId", String.valueOf(ROOM));
        body.put("runId", String.valueOf(runId));
        body.put("source", complaintId == null ? "DATA_PATTERN" : "COMPLAINT");
        if (complaintId != null) {
            body.put("complaintId", String.valueOf(complaintId));
        }
        body.put("text", TEXT);
        body.put("options", OPTIONS);
        body.put("evidenceIds", List.of());
        return body;
    }

    private void overdueTask() {
        long id = creation.createManual(ROOM, ME, new NewTaskCommand("시험 할 일", null,
                NOW.plus(Duration.ofDays(1)), null, List.of(), 90, List.of("초안"), List.of(), null));
        jdbc.update("update tasks set due_at = ? where id = ?", Timestamp.from(NOW.minusSeconds(3600)), id);
    }

    private static Map<String, Object> key(Draft draft) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("roomId", String.valueOf(ROOM));
        body.put("runId", String.valueOf(draft.runId()));
        body.put("proposalId", String.valueOf(draft.proposalId()));
        body.put("version", draft.version());
        body.put("contentHash", draft.hash());
        return body;
    }

    private static Map<String, Object> with(Map<String, Object> body, String field, Object value) {
        body.put(field, value);
        return body;
    }

    private static String reviewUrl(long proposalId) {
        return PROPOSALS + "/" + proposalId + "/reviews";
    }

    private MockHttpServletResponse review(Draft draft) throws Exception {
        return review(key(draft), draft);
    }

    // 경로의 제안 ID는 draft의 것을 쓰고 본문만 바꿔 보낸다
    private MockHttpServletResponse review(Map<String, Object> body, Draft draft) throws Exception {
        return call(reviewUrl(draft.proposalId()), body);
    }

    private MockHttpServletResponse call(String url, Map<String, Object> body) throws Exception {
        return perform(post(url)
                .header("Authorization", "Bearer " + TOKEN)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    private MockHttpServletResponse perform(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request).andReturn().getResponse();
    }

    private void assertNothingReviewed() {
        assertThat(count("proposal_reviews")).isZero();
        assertThat(proposalStatus()).isEqualTo("DRAFT");
    }

    private String proposalStatus() {
        return jdbc.queryForObject("select status from rule_proposals", String.class);
    }

    private String complaintStatus() {
        return jdbc.queryForObject("select status from complaints", String.class);
    }

    private long count(String fromAndWhere) {
        return jdbc.queryForObject("select count(*) from " + fromAndWhere, Long.class);
    }

    private static String text(MockHttpServletResponse response) throws Exception {
        return response.getContentAsString(StandardCharsets.UTF_8);
    }

    private static void assertError(MockHttpServletResponse response, int status, String code) throws Exception {
        assertThat(response.getStatus()).isEqualTo(status);
        assertThat(JsonPath.<String>read(text(response), "$.code")).isEqualTo(code);
    }

    private static HttpServer startStub() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
            server.createContext("/", exchange -> {
                RECEIVED_REQUESTS.add(new Received(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                        exchange.getRequestHeaders().getFirst("Authorization"),
                        exchange.getRequestHeaders().getFirst("Content-Type"),
                        new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
                byte[] body = stubBody.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                // 길이 0을 그대로 주면 chunked가 되므로, 빈 본문은 -1(본문 없음)로 보낸다
                exchange.sendResponseHeaders(stubStatus, body.length == 0 ? -1 : body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
