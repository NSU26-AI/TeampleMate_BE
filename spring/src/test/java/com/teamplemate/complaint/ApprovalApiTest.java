/*
 * 제보자 승인 대기(A108)와 확인 카드 조회·응답(A076·A077)의 수용 기준을 고정하는 통합 테스트(이슈 #30 작업 7).
 * 기준: task-7-brief, 계획의 상태 전이 표, API 명세 A076·A077·A108과 8절 2·8번, openapi Approval·ApprovalResponse·
 *       ProposalKey, PRD F-14, CLAUDE.md 7절(제보자 승인 없는 게시 금지, 24시간 만료, 원문·제보자 비노출).
 *
 * 무엇을 막으려는가
 *   - 제보자가 아닌 사람(팀원, 방장)이 확인 카드의 존재를 알게 되는 것
 *   - 24시간이 지난 뒤의 승인이 통과되는 것, 승인과 거절이 둘 다 반영되는 것
 *   - 승인하자마자 팀에 투표나 메시지가 생기는 것(게시는 다음 배치의 일)
 *
 * 초안과 검토 통과 기록은 실제 A106·A107로 만든다. AI, A 도메인, 투표 엔진은 Fake다.
 * 문구와 이름은 모두 시험용 가짜 값이다(CLAUDE.md 2절).
 */
package com.teamplemate.complaint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.jayway.jsonpath.JsonPath;
import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.agentrun.service.TriggerType;
import com.teamplemate.complaint.port.FakeAttendancePort;
import com.teamplemate.complaint.port.FakeMemberNamePort;
import com.teamplemate.complaint.port.FakeReviewGatewayPort;
import com.teamplemate.complaint.port.FakeRuleVotePort;
import com.teamplemate.conversation.port.FakePushPort;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.task.service.TaskCreationService;
import com.teamplemate.task.service.TaskCreationService.NewTaskCommand;
import jakarta.servlet.Filter;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.ServletContextInitializer;
import org.springframework.boot.web.servlet.ServletContextInitializerBeans;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
@ExtendWith(OutputCaptureExtension.class)
@RecordApplicationEvents
class ApprovalApiTest {

    // 투표 엔진(A 도메인) 호출이 승인 과정에서 한 번도 없는지 세기 위한 Fake
    @TestConfiguration(proxyBeanMethods = false)
    static class VoteConfig {
        @Bean
        @Primary
        FakeRuleVotePort fakeRuleVotePort() {
            return new FakeRuleVotePort();
        }
    }

    private static final String TOKEN = "test-internal-service-token";

    private static final long ROOM = 1L;
    private static final long OTHER_ROOM = 2L;
    private static final long ME = 10L;
    private static final long MATE = 11L;
    private static final long OWNER = 12L;
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");
    private static final Duration TIMEOUT = Duration.ofHours(24);
    private static final String PROPOSALS = "/internal/v1/rule-proposals";
    private static final String NAME = "시험팀원가";
    private static final String TEXT = "회의에 늦을 때는 10분 전에 팀 대화에 알리기";
    private static final List<String> OPTIONS = List.of("찬성", "반대");
    private static final String CARD = "이렇게 팀에 올릴게요, 괜찮아요?";

    @DynamicPropertySource
    static void serviceToken(DynamicPropertyRegistry registry) {
        registry.add("SPRING_SERVICE_TOKEN", () -> TOKEN);
    }

    private final JsonMapper json = new JsonMapper();
    private final MockMvc mvc;
    private final JdbcTemplate jdbc;
    private final AgentRunService runs;
    private final TaskCreationService creation;
    private final FakeRoomClockPort clock;
    private final FakeCurrentMemberPort currentMember;
    private final FakeMemberNamePort names;
    private final FakeAttendancePort attendance;
    private final FakeReviewGatewayPort gateway;
    private final FakePushPort push;
    private final FakeRuleVotePort votes;

    @Autowired
    ApprovalApiTest(WebApplicationContext context, JdbcTemplate jdbc, AgentRunService runs,
            TaskCreationService creation, FakeRoomClockPort clock, FakeCurrentMemberPort currentMember,
            FakeMemberNamePort names, FakeAttendancePort attendance, FakeReviewGatewayPort gateway, FakePushPort push,
            FakeRuleVotePort votes) {
        this.mvc = mockMvcWithFilters(context);
        this.jdbc = jdbc;
        this.runs = runs;
        this.creation = creation;
        this.clock = clock;
        this.currentMember = currentMember;
        this.names = names;
        this.attendance = attendance;
        this.gateway = gateway;
        this.push = push;
        this.votes = votes;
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
        currentMember.clear();
        names.clear();
        attendance.clear();
        gateway.clear();
        push.clear();
        votes.clear();
        for (long roomId : new long[] {ROOM, OTHER_ROOM}) {
            clock.setRoomNow(roomId, NOW);
            clock.setRoomZone(roomId, ZoneId.of("Asia/Seoul"));
            names.setNames(roomId, List.of(NAME));
        }
        attendance.setLate(ROOM, 2);
        signIn(ME);
    }

    // ---------------------------------------------------------------------------
    // A108 승인 대기 진입
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("A108은 201 Approval(24시간 뒤 만료, PENDING)을 돌려주고 고충·제안은 AWAITING_APPROVAL, 실행은 INTERRUPTED가 된다")
    void requestCreatesPendingApproval() throws Exception {
        Draft draft = passedDraft();

        MockHttpServletResponse response = requestApproval(draft);

        assertThat(response.getStatus()).isEqualTo(201);
        Map<String, Object> body = JsonPath.read(text(response), "$");
        assertThat(body).containsOnlyKeys("id", "proposalVersion", "text", "options", "contentHash", "status",
                "expiresAt");
        assertThat(body).containsEntry("proposalVersion", 1).containsEntry("text", TEXT)
                .containsEntry("options", OPTIONS).containsEntry("contentHash", draft.hash())
                .containsEntry("status", "PENDING");
        assertThat(OffsetDateTime.parse((String) body.get("expiresAt")).toInstant()).isEqualTo(NOW.plus(TIMEOUT));

        Map<String, Object> saved = jdbc.queryForMap("select * from proposal_approvals");
        assertThat(saved).containsEntry("id", Long.parseLong((String) body.get("id")))
                .containsEntry("proposal_id", draft.proposalId()).containsEntry("proposal_version", 1)
                .containsEntry("content_hash", draft.hash()).containsEntry("reporter_member_id", ME)
                .containsEntry("status", "PENDING").containsEntry("responded_at", null);
        assertStates("AWAITING_APPROVAL");
        assertThat(column("select status from agent_runs where id = " + draft.runId())).isEqualTo("INTERRUPTED");
        assertNothingPublished();
    }

    @Test
    @DisplayName("확인 카드는 kind=APPROVAL_CARD인 PRIVATE 메시지 1건이고 제보자에게만 알린다")
    void cardGoesOnlyToReporter() throws Exception {
        Draft draft = passedDraft();
        push.clear();

        long approval = approvalId(requestApproval(draft));

        List<Map<String, Object>> cards = jdbc.queryForList("select * from messages where kind = 'APPROVAL_CARD'");
        assertThat(cards).hasSize(1);
        assertThat(cards.getFirst()).containsEntry("visibility", "PRIVATE").containsEntry("private_member_id", ME)
                .containsEntry("sender_member_id", null).containsEntry("approval_id", approval)
                .containsEntry("room_id", ROOM);
        assertThat((String) cards.getFirst().get("body")).contains(CARD);
        assertThat(count("messages where visibility = 'TEAM'")).isZero();
        assertThat(push.memberCalls()).containsExactly(new FakePushPort.MemberCall(ROOM, ME));
        assertThat(push.teamCalls()).isEmpty();
    }

    @Test
    @DisplayName("확인 카드는 제보자의 1:1 대화에만 보이고 팀 대화와 다른 팀원·방장의 1:1 대화에는 없다")
    void cardInvisibleToOthers() throws Exception {
        String approval = String.valueOf(approvalId(requestApproval(passedDraft())));

        String mine = text(perform(get("/api/v1/rooms/" + ROOM + "/private-messages/me")));
        assertThat(JsonPath.<List<String>>read(mine, "$.items[?(@.kind == 'APPROVAL_CARD')].approvalId"))
                .containsExactly(approval);

        for (long other : new long[] {MATE, OWNER}) {
            currentMember.signIn(ROOM, other, other == OWNER);
            for (String path : new String[] {"/messages", "/private-messages/me"}) {
                MockHttpServletResponse response = perform(get("/api/v1/rooms/" + ROOM + path));
                assertThat(response.getStatus()).isEqualTo(200);
                assertThat(text(response)).doesNotContain("APPROVAL_CARD", CARD);
            }
        }
    }

    @Test
    @DisplayName("같은 버전을 다른 실행에서 다시 요청하면 기존 승인을 돌려주고 승인·카드·만료 시각이 늘거나 바뀌지 않는다")
    void sameVersionReturnsExistingApproval() throws Exception {
        Draft draft = passedDraft();
        long first = approvalId(requestApproval(draft));
        clock.setRoomNow(ROOM, NOW.plus(Duration.ofHours(1)));
        long nextRun = runs.startPrivate(ROOM, TriggerType.COMPLAINT_BATCH, "retry-run", ME);

        MockHttpServletResponse again = requestApproval(draft.withRun(nextRun));

        assertThat(again.getStatus()).isEqualTo(201);
        assertThat(approvalId(again)).isEqualTo(first);
        assertThat(OffsetDateTime.parse(JsonPath.<String>read(text(again), "$.expiresAt")).toInstant())
                .isEqualTo(NOW.plus(TIMEOUT));
        assertThat(count("proposal_approvals")).isOne();
        assertThat(count("messages where kind = 'APPROVAL_CARD'")).isOne();
    }

    // 응답을 못 받은 AI 서버가 같은 요청을 다시 보내는 경우다. 막으면 승인 대기 진입을 확인할 방법이 없다
    @Test
    @DisplayName("A108로 멈춘 실행이 같은 버전·해시로 다시 부르면 기존 승인을 201로 돌려주고 승인·카드는 늘지 않는다")
    void interruptedRunCanRetry() throws Exception {
        Draft draft = passedDraft();
        long first = approvalId(requestApproval(draft));
        clock.setRoomNow(ROOM, NOW.plus(Duration.ofHours(1)));

        MockHttpServletResponse again = requestApproval(draft);

        assertThat(again.getStatus()).isEqualTo(201);
        assertThat(approvalId(again)).isEqualTo(first);
        assertThat(OffsetDateTime.parse(JsonPath.<String>read(text(again), "$.expiresAt")).toInstant())
                .isEqualTo(NOW.plus(TIMEOUT));
        assertThat(count("proposal_approvals")).isOne();
        assertThat(count("messages where kind = 'APPROVAL_CARD'")).isOne();
        assertThat(column("select status from agent_runs where id = " + draft.runId())).isEqualTo("INTERRUPTED");
    }

    // 재시도 허용이 멈춘 실행에 다른 권한을 주면 안 된다
    @Test
    @DisplayName("멈춘 실행의 다른 도구·다른 버전·해시, 타인의 멈춘 실행, 그 밖의 상태의 실행은 403이다")
    void interruptedRunAllowsOnlyRetry() throws Exception {
        Draft draft = passedDraft();
        approvalId(requestApproval(draft));

        assertError(review(draft), 403, "INVALID_RUN_CAPABILITY");
        assertError(call(approvalRequestUrl(draft), with(key(draft), "version", 2)), 403, "INVALID_RUN_CAPABILITY");
        assertError(call(approvalRequestUrl(draft), with(key(draft), "contentHash", "0".repeat(64))), 403,
                "INVALID_RUN_CAPABILITY");
        long mates = runs.startPrivate(ROOM, TriggerType.COMPLAINT_BATCH, "mate-run", MATE);
        runs.interrupt(mates);
        assertError(requestApproval(draft.withRun(mates)), 403, "INVALID_RUN_CAPABILITY");
        for (String status : new String[] {"SUCCEEDED", "FAILED", "LIMITED"}) {
            jdbc.update("update agent_runs set status = ? where id = ?", status, draft.runId());
            assertError(requestApproval(draft), 403, "INVALID_RUN_CAPABILITY");
        }
    }

    @RepeatedTest(5)
    @DisplayName("같은 실행의 A108 두 개가 동시에 오면 둘 다 201이고 승인·카드는 1건이다")
    void concurrentSameRunRequests() throws Exception {
        Draft draft = passedDraft();
        CountDownLatch start = new CountDownLatch(1);

        List<Integer> statuses = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            List<Future<MockHttpServletResponse>> results = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return requestApproval(draft);
                }));
            }
            start.countDown();
            for (Future<MockHttpServletResponse> result : results) {
                statuses.add(result.get().getStatus());
            }
        }

        assertThat(statuses).containsExactly(201, 201);
        assertThat(count("proposal_approvals")).isOne();
        assertThat(count("messages where kind = 'APPROVAL_CARD'")).isOne();
    }

    @Test
    @DisplayName("검토를 통과하지 않은 제안(DRAFT, REVIEW_FAILED)은 409 INVALID_STATE이고 승인과 카드를 만들지 않는다")
    void notPassedRejected() throws Exception {
        Draft draft = draftOnly();
        assertError(requestApproval(draft), 409, "INVALID_STATE");

        gateway.reject("TARGETING");
        assertThat(review(draft).getStatus()).isEqualTo(200);
        assertError(requestApproval(draft), 409, "INVALID_STATE");

        assertNoApproval();
    }

    @Test
    @DisplayName("데이터 패턴 제안은 제보자가 없으므로 승인 대기에 들어갈 수 없다")
    void dataPatternRejected() throws Exception {
        overdueTask();
        overdueTask();
        long run = runs.start(ROOM, TriggerType.HOURLY, "hourly-data");
        Draft draft = saved(run, call(PROPOSALS, draftBody(run, null)));
        assertThat(review(draft).getStatus()).isEqualTo(200);

        // 팀 실행은 PRIVATE 조건(403), 제보자 비공개 실행은 고충 출처 조건(409)에 걸린다
        assertError(requestApproval(draft), 403, "FORBIDDEN");
        long mine = runs.startPrivate(ROOM, TriggerType.COMPLAINT_BATCH, "mine", ME);
        assertError(requestApproval(draft.withRun(mine)), 409, "INVALID_STATE");

        assertThat(count("proposal_approvals")).isZero();
        assertThat(count("messages where kind = 'APPROVAL_CARD'")).isZero();
    }

    @Test
    @DisplayName("요청의 버전이나 해시가 지금 초안과 다르면 409 APPROVAL_VERSION_MISMATCH")
    void staleKeyRejected() throws Exception {
        Draft draft = passedDraft();

        assertError(call(approvalRequestUrl(draft), with(key(draft), "version", 2)), 409,
                "APPROVAL_VERSION_MISMATCH");
        assertError(call(approvalRequestUrl(draft), with(key(draft), "contentHash", "0".repeat(64))), 409,
                "APPROVAL_VERSION_MISMATCH");

        assertNoApproval();
    }

    @Test
    @DisplayName("검토 통과 기록의 해시와 지금 초안의 해시가 다르면 409이고 승인을 만들지 않는다")
    void reviewHashMustMatch() throws Exception {
        Draft draft = passedDraft();
        String changed = "1".repeat(64);
        jdbc.update("update rule_proposals set content_hash = ?", changed);

        MockHttpServletResponse response = call(approvalRequestUrl(draft), with(key(draft), "contentHash", changed));

        assertThat(response.getStatus()).isEqualTo(409);
        assertNoApproval();
    }

    @Test
    @DisplayName("제보자의 비공개 실행이 아니면(다른 팀원의 실행, 팀 실행) 403, 다른 방 실행의 값으로 만든 요청은 거절한다")
    void onlyReporterRun() throws Exception {
        Draft draft = passedDraft();
        long mates = runs.startPrivate(ROOM, TriggerType.COMPLAINT_BATCH, "mate-run", MATE);
        long team = runs.start(ROOM, TriggerType.HOURLY, "team-run");
        long otherRoom = runs.startPrivate(OTHER_ROOM, TriggerType.COMPLAINT_BATCH, "other-run", ME);

        assertError(requestApproval(draft.withRun(mates)), 403, "FORBIDDEN");
        assertError(requestApproval(draft.withRun(team)), 403, "FORBIDDEN");
        assertError(requestApproval(draft.withRun(otherRoom)), 403, "INVALID_RUN_CAPABILITY");
        Map<String, Object> crossRoom = with(key(draft.withRun(otherRoom)), "roomId", String.valueOf(OTHER_ROOM));
        assertError(call(approvalRequestUrl(draft), crossRoom), 404, "RESOURCE_NOT_FOUND");

        assertNoApproval();
    }

    @Test
    @DisplayName("A108은 서비스 토큰·Idempotency-Key가 필요하고, 경로와 본문의 제안 ID가 다르거나 미정의 필드가 있으면 거절한다")
    void requestValidation() throws Exception {
        Draft draft = passedDraft();
        String body = json.writeValueAsString(key(draft));

        assertThat(perform(post(approvalRequestUrl(draft)).header("Idempotency-Key", newKey())
                .contentType(MediaType.APPLICATION_JSON).content(body)).getStatus()).isEqualTo(401);
        assertError(perform(post(approvalRequestUrl(draft)).header("Authorization", "Bearer " + TOKEN)
                .contentType(MediaType.APPLICATION_JSON).content(body)), 400, "VALIDATION_ERROR");
        assertError(call(PROPOSALS + "/" + (draft.proposalId() + 1) + "/approval-requests", key(draft)), 400,
                "INVALID_FIELD_COMBINATION");
        assertError(call(approvalRequestUrl(draft), with(key(draft), "passed", true)), 400, "VALIDATION_ERROR");

        assertNoApproval();
    }

    // ---------------------------------------------------------------------------
    // A076 조회
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("A076은 제보자 본인에게 200 Approval을 돌려준다")
    void reporterReadsApproval() throws Exception {
        Draft draft = passedDraft();
        long approval = approvalId(requestApproval(draft));

        MockHttpServletResponse response = read(approval);

        assertThat(response.getStatus()).isEqualTo(200);
        Map<String, Object> body = JsonPath.read(text(response), "$");
        assertThat(body).containsOnlyKeys("id", "proposalVersion", "text", "options", "contentHash", "status",
                "expiresAt");
        assertThat(body).containsEntry("id", String.valueOf(approval)).containsEntry("text", TEXT)
                .containsEntry("options", OPTIONS).containsEntry("contentHash", draft.hash())
                .containsEntry("status", "PENDING");
    }

    @Test
    @DisplayName("A076·A077은 타인·방장·다른 방 경로·없는 ID에 404이고 아무것도 바뀌지 않는다")
    void othersGet404() throws Exception {
        Draft draft = passedDraft();
        long approval = approvalId(requestApproval(draft));
        // 경로가 실제로 동작하는지 먼저 확인한다. 아니면 아래 404는 아무것도 증명하지 못한다
        assertThat(read(approval).getStatus()).isEqualTo(200);

        for (long other : new long[] {MATE, OWNER}) {
            currentMember.signIn(ROOM, other, other == OWNER);
            assertError(read(approval), 404, "RESOURCE_NOT_FOUND");
            assertError(respond(approval, draft, "APPROVE"), 404, "RESOURCE_NOT_FOUND");
        }
        currentMember.signIn(OTHER_ROOM, ME, false);
        assertError(perform(get(approvalUrl(OTHER_ROOM, approval))), 404, "RESOURCE_NOT_FOUND");
        assertError(respond(OTHER_ROOM, approval, responseBody(draft, "APPROVE")), 404, "RESOURCE_NOT_FOUND");
        signIn(ME);
        assertError(read(approval + 1), 404, "RESOURCE_NOT_FOUND");
        assertError(respond(approval + 1, draft, "APPROVE"), 404, "RESOURCE_NOT_FOUND");

        assertThat(approvalStatus()).isEqualTo("PENDING");
        assertStates("AWAITING_APPROVAL");
    }

    @Test
    @DisplayName("타인은 만료된 승인도 404이며 그 요청으로 만료 상태가 저장되지 않는다")
    void othersCannotTouchExpired() throws Exception {
        Draft draft = passedDraft();
        long approval = approvalId(requestApproval(draft));
        clock.setRoomNow(ROOM, NOW.plus(TIMEOUT));
        signIn(MATE);

        assertError(read(approval), 404, "RESOURCE_NOT_FOUND");
        assertError(respond(approval, draft, "APPROVE"), 404, "RESOURCE_NOT_FOUND");

        assertThat(approvalStatus()).isEqualTo("PENDING");
    }

    // ---------------------------------------------------------------------------
    // A077 응답
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("APPROVE는 200 APPROVED로 저장하고 ApprovalResponded 이벤트를 1번 내며, 투표와 팀 메시지는 0건이다")
    void approveDoesNotPublish(ApplicationEvents events) throws Exception {
        Draft draft = passedDraft();
        long approval = approvalId(requestApproval(draft));
        clock.setRoomNow(ROOM, NOW.plus(Duration.ofHours(2)));

        MockHttpServletResponse response = respond(approval, draft, "APPROVE");

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(JsonPath.<String>read(text(response), "$.status")).isEqualTo("APPROVED");
        assertThat(approvalStatus()).isEqualTo("APPROVED");
        assertThat(jdbc.queryForObject("select responded_at from proposal_approvals", Timestamp.class).toInstant())
                .isEqualTo(NOW.plus(Duration.ofHours(2)));
        assertStates("APPROVED");
        assertThat(respondedEvents(events)).isOne();
        assertNothingPublished();
    }

    @Test
    @DisplayName("REJECT는 200 REJECTED로 저장하고 고충·제안도 REJECTED가 되며 아무것도 게시하지 않는다")
    void rejectIsStored() throws Exception {
        Draft draft = passedDraft();
        long approval = approvalId(requestApproval(draft));

        MockHttpServletResponse response = respond(approval, draft, "REJECT");

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(JsonPath.<String>read(text(response), "$.status")).isEqualTo("REJECTED");
        assertThat(approvalStatus()).isEqualTo("REJECTED");
        assertStates("REJECTED");
        assertNothingPublished();
    }

    @Test
    @DisplayName("같은 결정을 다시 보내면 200(이벤트는 한 번뿐), 다른 결정은 409 INVALID_STATE")
    void repeatedDecision(ApplicationEvents events) throws Exception {
        Draft draft = passedDraft();
        long approval = approvalId(requestApproval(draft));
        assertThat(respond(approval, draft, "APPROVE").getStatus()).isEqualTo(200);

        MockHttpServletResponse again = respond(approval, draft, "APPROVE");

        assertThat(again.getStatus()).isEqualTo(200);
        assertThat(JsonPath.<String>read(text(again), "$.status")).isEqualTo("APPROVED");
        assertError(respond(approval, draft, "REJECT"), 409, "INVALID_STATE");
        assertThat(approvalStatus()).isEqualTo("APPROVED");
        assertStates("APPROVED");
        assertThat(respondedEvents(events)).isOne();
    }

    @Test
    @DisplayName("거절한 뒤의 승인은 409 INVALID_STATE이고 REJECTED로 남는다")
    void approveAfterRejectRejected() throws Exception {
        Draft draft = passedDraft();
        long approval = approvalId(requestApproval(draft));
        assertThat(respond(approval, draft, "REJECT").getStatus()).isEqualTo(200);
        assertThat(respond(approval, draft, "REJECT").getStatus()).isEqualTo(200);

        assertError(respond(approval, draft, "APPROVE"), 409, "INVALID_STATE");

        assertStates("REJECTED");
    }

    @Test
    @DisplayName("응답의 버전이나 해시가 카드와 다르면 409 APPROVAL_VERSION_MISMATCH이고 PENDING으로 남는다")
    void responseVersionMismatch() throws Exception {
        Draft draft = passedDraft();
        long approval = approvalId(requestApproval(draft));

        assertError(respond(ROOM, approval, with(responseBody(draft, "APPROVE"), "proposalVersion", 2)), 409,
                "APPROVAL_VERSION_MISMATCH");
        assertError(respond(ROOM, approval, with(responseBody(draft, "APPROVE"), "contentHash", "0".repeat(64))),
                409, "APPROVAL_VERSION_MISMATCH");

        assertThat(approvalStatus()).isEqualTo("PENDING");
        assertStates("AWAITING_APPROVAL");
    }

    @Test
    @DisplayName("A077은 Idempotency-Key가 필수이고, 잘못된 decision·빠진 필드·미정의 필드는 400이다")
    void responseValidation() throws Exception {
        Draft draft = passedDraft();
        long approval = approvalId(requestApproval(draft));

        assertError(perform(put(responseUrl(ROOM, approval)).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(responseBody(draft, "APPROVE")))), 400, "VALIDATION_ERROR");
        assertError(respond(ROOM, approval, responseBody(draft, "MAYBE")), 400, "VALIDATION_ERROR");
        for (String field : new String[] {"proposalVersion", "contentHash", "decision"}) {
            Map<String, Object> missing = responseBody(draft, "APPROVE");
            missing.remove(field);
            assertError(respond(ROOM, approval, missing), 400, "VALIDATION_ERROR");
        }
        assertError(respond(ROOM, approval, with(responseBody(draft, "APPROVE"), "publishNow", true)), 400,
                "VALIDATION_ERROR");

        assertThat(approvalStatus()).isEqualTo("PENDING");
    }

    // ---------------------------------------------------------------------------
    // 24시간 만료
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("24시간이 되기 1초 전에는 승인할 수 있다")
    void justBeforeExpiry() throws Exception {
        Draft draft = passedDraft();
        long approval = approvalId(requestApproval(draft));
        clock.setRoomNow(ROOM, NOW.plus(TIMEOUT).minusSeconds(1));

        assertThat(respond(approval, draft, "APPROVE").getStatus()).isEqualTo(200);

        assertStates("APPROVED");
    }

    @Test
    @DisplayName("정확히 24시간이면 만료다. 응답은 409 APPROVAL_EXPIRED이고 EXPIRED 저장은 되돌려지지 않는다")
    void exactlyTimeoutIsExpired(ApplicationEvents events) throws Exception {
        Draft draft = passedDraft();
        long approval = approvalId(requestApproval(draft));
        clock.setRoomNow(ROOM, NOW.plus(TIMEOUT));

        assertError(respond(approval, draft, "APPROVE"), 409, "APPROVAL_EXPIRED");

        assertThat(approvalStatus()).isEqualTo("EXPIRED");
        assertStates("EXPIRED");
        // 이미 만료로 저장된 뒤의 재시도(거절 포함)도 같은 오류다
        assertError(respond(approval, draft, "APPROVE"), 409, "APPROVAL_EXPIRED");
        assertError(respond(approval, draft, "REJECT"), 409, "APPROVAL_EXPIRED");
        assertThat(respondedEvents(events)).isZero();
        assertNothingPublished();
    }

    @Test
    @DisplayName("만료된 PENDING을 조회하면 200 EXPIRED이고 승인·고충·제안이 EXPIRED로 저장된다")
    void readingExpiredStoresExpired() throws Exception {
        Draft draft = passedDraft();
        long approval = approvalId(requestApproval(draft));
        clock.setRoomNow(ROOM, NOW.plus(TIMEOUT));

        MockHttpServletResponse response = read(approval);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(JsonPath.<String>read(text(response), "$.status")).isEqualTo("EXPIRED");
        assertThat(approvalStatus()).isEqualTo("EXPIRED");
        assertStates("EXPIRED");
        assertError(respond(approval, draft, "APPROVE"), 409, "APPROVAL_EXPIRED");
        assertNothingPublished();
    }

    @Test
    @DisplayName("24시간 안에 승인한 건은 그 뒤에 조회해도 APPROVED이고 같은 결정 재요청은 200이다")
    void answeredApprovalDoesNotExpire() throws Exception {
        Draft draft = passedDraft();
        long approval = approvalId(requestApproval(draft));
        assertThat(respond(approval, draft, "APPROVE").getStatus()).isEqualTo(200);
        clock.setRoomNow(ROOM, NOW.plus(TIMEOUT).plusSeconds(1));

        assertThat(JsonPath.<String>read(text(read(approval)), "$.status")).isEqualTo("APPROVED");
        assertThat(respond(approval, draft, "APPROVE").getStatus()).isEqualTo(200);
        assertStates("APPROVED");
    }

    @Test
    @DisplayName("A074·A075의 approvalId는 PENDING일 때만 있고, 만료 시각이 지난 PENDING과 응답한 승인은 null이다")
    void complaintListHidesExpiredApproval() throws Exception {
        Draft draft = passedDraft();
        String approval = String.valueOf(approvalId(requestApproval(draft)));
        String mine = "/api/v1/rooms/" + ROOM + "/complaints/me";
        assertThat(JsonPath.<String>read(text(perform(get(mine))), "$[0].approvalId")).isEqualTo(approval);

        // A076을 부르지 않아 저장된 상태는 아직 PENDING이다
        clock.setRoomNow(ROOM, NOW.plus(TIMEOUT));

        assertThat(JsonPath.<Object>read(text(perform(get(mine))), "$[0].approvalId")).isNull();
        String complaintId = JsonPath.read(text(perform(get(mine))), "$[0].id");
        assertThat(JsonPath.<Object>read(text(perform(get(mine + "/" + complaintId))), "$.approvalId")).isNull();
    }

    // ---------------------------------------------------------------------------
    // 동시 응답
    // ---------------------------------------------------------------------------

    @RepeatedTest(5)
    @DisplayName("승인과 거절이 동시에 오면 하나만 200, 다른 하나는 409 INVALID_STATE이고 이긴 결정만 저장된다")
    void concurrentDecisions() throws Exception {
        Draft draft = passedDraft();
        long approval = approvalId(requestApproval(draft));
        CountDownLatch start = new CountDownLatch(1);
        List<String> decisions = List.of("APPROVE", "REJECT");

        List<MockHttpServletResponse> responses = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(decisions.size())) {
            List<Future<MockHttpServletResponse>> results = decisions.stream().map(decision -> pool.submit(() -> {
                start.await();
                return respond(approval, draft, decision);
            })).toList();
            start.countDown();
            for (Future<MockHttpServletResponse> result : results) {
                responses.add(result.get());
            }
        }

        assertThat(responses).extracting(MockHttpServletResponse::getStatus).containsExactlyInAnyOrder(200, 409);
        for (MockHttpServletResponse response : responses) {
            if (response.getStatus() == 409) {
                assertThat(JsonPath.<String>read(text(response), "$.code")).isEqualTo("INVALID_STATE");
            }
        }
        String winner = responses.get(0).getStatus() == 200 ? "APPROVED" : "REJECTED";
        assertThat(approvalStatus()).isEqualTo(winner);
        assertStates(winner);
    }

    // ---------------------------------------------------------------------------
    // 로그
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("spring.web DEBUG 로그를 켜도 A108·A076·A077의 제안 문구·선택지와 카드 문구가 로그에 남지 않는다")
    void debugLogHidesCardText(CapturedOutput output) throws Exception {
        String textMarker = "secret-card-5d1a";
        String optionMarker = "secret-choice-8b4f";
        long complaint = complaint(ME);
        long run = complaintRun(complaint, ME);
        Map<String, Object> draftBody = draftBody(run, complaint);
        draftBody.put("text", textMarker);
        draftBody.put("options", List.of(optionMarker, "반대"));
        Draft draft = saved(run, call(PROPOSALS, draftBody));
        assertThat(review(draft).getStatus()).isEqualTo(200);
        int before = output.getAll().length();

        LoggingSystem logging = LoggingSystem.get(getClass().getClassLoader());
        logging.setLogLevel("org.springframework.web", LogLevel.DEBUG);
        try {
            long approval = approvalId(requestApproval(draft));
            assertThat(read(approval).getStatus()).isEqualTo(200);
            assertThat(respond(approval, draft, "APPROVE").getStatus()).isEqualTo(200);
        } finally {
            // null: 설정 파일의 값으로 되돌린다
            logging.setLogLevel("org.springframework.web", null);
        }

        // 디버그 로그가 실제로 켜졌는지 먼저 확인한다. 꺼져 있으면 아래 검사는 아무것도 확인하지 못한다
        String logged = output.getAll().substring(before);
        assertThat(logged).contains("RequestResponseBodyMethodProcessor");
        assertThat(logged).doesNotContain(textMarker, optionMarker, CARD);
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

    private void signIn(long memberId) {
        currentMember.signIn(ROOM, memberId, false);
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

    // 검토 전(DRAFT)의 고충 초안
    private Draft draftOnly() throws Exception {
        long complaint = complaint(ME);
        long run = complaintRun(complaint, ME);
        return saved(run, call(PROPOSALS, draftBody(run, complaint)));
    }

    // 검토까지 통과한(REVIEW_PASSED) 고충 초안
    private Draft passedDraft() throws Exception {
        Draft draft = draftOnly();
        assertThat(review(draft).getStatus()).as("A107 검토").isEqualTo(200);
        return draft;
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

    private static Map<String, Object> responseBody(Draft draft, String decision) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("proposalVersion", draft.version());
        body.put("contentHash", draft.hash());
        body.put("decision", decision);
        return body;
    }

    private static Map<String, Object> with(Map<String, Object> body, String field, Object value) {
        body.put(field, value);
        return body;
    }

    private MockHttpServletResponse review(Draft draft) throws Exception {
        return call(PROPOSALS + "/" + draft.proposalId() + "/reviews", key(draft));
    }

    private static String approvalRequestUrl(Draft draft) {
        return PROPOSALS + "/" + draft.proposalId() + "/approval-requests";
    }

    private MockHttpServletResponse requestApproval(Draft draft) throws Exception {
        return call(approvalRequestUrl(draft), key(draft));
    }

    private long approvalId(MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).as("A108 승인 대기").isEqualTo(201);
        return Long.parseLong(JsonPath.<String>read(text(response), "$.id"));
    }

    private static String approvalUrl(long roomId, long approvalId) {
        return "/api/v1/rooms/" + roomId + "/approvals/me/" + approvalId;
    }

    private static String responseUrl(long roomId, long approvalId) {
        return approvalUrl(roomId, approvalId) + "/response";
    }

    private MockHttpServletResponse read(long approvalId) throws Exception {
        return perform(get(approvalUrl(ROOM, approvalId)));
    }

    private MockHttpServletResponse respond(long approvalId, Draft draft, String decision) throws Exception {
        return respond(ROOM, approvalId, responseBody(draft, decision));
    }

    private MockHttpServletResponse respond(long roomId, long approvalId, Map<String, Object> body) throws Exception {
        return perform(put(responseUrl(roomId, approvalId))
                .header("Idempotency-Key", newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    // 내부 API 호출(서비스 토큰 + 멱등키)
    private MockHttpServletResponse call(String url, Map<String, Object> body) throws Exception {
        return perform(post(url)
                .header("Authorization", "Bearer " + TOKEN)
                .header("Idempotency-Key", newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    private static String newKey() {
        return UUID.randomUUID().toString();
    }

    private MockHttpServletResponse perform(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request).andReturn().getResponse();
    }

    // 이벤트 타입은 아직 없는 클래스라 이름으로 센다(컴파일 오류가 아니라 단언 실패가 나게 한다)
    private static long respondedEvents(ApplicationEvents events) {
        return events.stream(Object.class)
                .filter(event -> event.getClass().getSimpleName().equals("ApprovalResponded"))
                .count();
    }

    private void assertStates(String status) {
        assertThat(column("select status from complaints")).as("고충 상태").isEqualTo(status);
        assertThat(column("select status from rule_proposals")).as("제안 상태").isEqualTo(status);
    }

    private String approvalStatus() {
        return column("select status from proposal_approvals");
    }

    private String column(String sql) {
        return jdbc.queryForObject(sql, String.class);
    }

    private void assertNoApproval() {
        assertThat(count("proposal_approvals")).isZero();
        assertThat(count("messages where kind = 'APPROVAL_CARD'")).isZero();
        assertThat(column("select status from rule_proposals")).isNotEqualTo("AWAITING_APPROVAL");
    }

    private void assertNothingPublished() {
        assertThat(votes.calls()).isEmpty();
        assertThat(count("rule_proposals where published_vote_id is not null")).isZero();
        assertThat(count("messages where visibility = 'TEAM' or vote_id is not null")).isZero();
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
}
