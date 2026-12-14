/*
 * A078 판단 기록의 검토 결과(review)와 고충 가리기를 고정하는 통합 테스트(이슈 #30 작업 9).
 * 기준: task-9-brief, API 명세 A070·A078·A105·A107, openapi Trace·ReviewSummary, PRD F-13·F-14·F-20,
 *       CLAUDE.md 7절(원문·제보자·출처 비노출).
 *
 * 무엇을 막으려는가
 *   - 팀이 판단 기록을 보고 고충에서 나온 제안이 있다는 것을 알게 되는 것(review, 규칙 투표 단계, 빠진 순번)
 *   - AI가 쓴 문장(고충 내용이 섞일 수 있다)이 판단 기록에 저장되는 것
 *
 * 초안, 검토, 승인, 메시지, 게시는 실제 A106·A107·A108·A105·send_message·A104로 만든다.
 * AI, A 도메인, 투표 엔진은 Fake다. 문구와 이름은 모두 시험용 가짜 값이다(CLAUDE.md 2절).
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
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class TraceReviewApiTest {

    // 투표 엔진은 A 도메인이라 Fake로 대신한다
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
    private static final long ME = 10L;
    private static final long MATE = 11L;
    // 방 시각 2027-03-01 09:00(Asia/Seoul). 당일 21:00 배치는 BATCH다
    private static final Instant NOW = Instant.parse("2027-03-01T00:00:00Z");
    private static final Instant BATCH = Instant.parse("2027-03-01T12:00:00Z");
    private static final String PROPOSALS = "/internal/v1/rule-proposals";
    private static final String TEXT = "회의에 늦을 때는 10분 전에 팀 대화에 알리기";
    // AI가 쓴 문장 자리. 저장되거나 응답에 나오면 안 되는 표식이다
    private static final String AI_REASON = "인공지능이쓴이유표식";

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
    private final FakeRuleVotePort votes;

    @Autowired
    TraceReviewApiTest(WebApplicationContext context, JdbcTemplate jdbc, AgentRunService runs,
            TaskCreationService creation, FakeRoomClockPort clock, FakeCurrentMemberPort currentMember,
            FakeMemberNamePort names, FakeAttendancePort attendance, FakeReviewGatewayPort gateway,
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
        votes.clear();
        clock.setRoomNow(ROOM, NOW);
        clock.setRoomZone(ROOM, ZoneId.of("Asia/Seoul"));
        names.setNames(ROOM, List.of("시험팀원가"));
        attendance.setLate(ROOM, 2);
        currentMember.signIn(ROOM, ME, false);
    }

    // ---------------------------------------------------------------------------
    // 본인(PRIVATE) 판단 기록의 검토 결과
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("F-20: 본인 확인 카드의 판단 기록에 검토 결과(통과, 사유 null)가 담기고 AI가 쓴 이유는 없다")
    void ownerSeesPassedReview() throws Exception {
        Draft draft = complaintDraft(TriggerType.COMPLAINT_BATCH);
        ok(review(draft));
        long card = approvalCard(draft);

        String body = ok(trace(card));

        assertReview(body, true, null);
        assertThat(JsonPath.<List<String>>read(body, "$.steps[*].tool")).containsExactly("review_proposal");
        assertThat(body).doesNotContain(AI_REASON);
    }

    @Test
    @DisplayName("F-20: 검토에 실패하면 passed=false이고 reasonCategory는 첫 번째 실패 사유다")
    void ownerSeesFirstFailureReason() throws Exception {
        Draft draft = complaintDraft(TriggerType.COMPLAINT_BATCH);
        gateway.reject("TARGETING", "EVIDENCE_MISMATCH");
        ok(review(draft));
        long reply = privateReply(draft.runId());

        assertReview(ok(trace(reply)), false, "TARGETING");
    }

    @Test
    @DisplayName("F-20: 실패 뒤 다시 써서 통과하면 최신 검토 결과(통과)를 보여 준다")
    void ownerSeesLatestReview() throws Exception {
        Draft first = complaintDraft(TriggerType.COMPLAINT_BATCH);
        gateway.reject("TARGETING");
        ok(review(first));
        long complaintId = jdbc.queryForObject("select id from complaints", Long.class);
        Draft second = saved(first.runId(), call(PROPOSALS, draftBody(first.runId(), complaintId)));
        assertThat(second.version()).isEqualTo(2);
        gateway.pass();
        ok(review(second));

        assertReview(ok(trace(privateReply(second.runId()))), true, null);
    }

    @Test
    @DisplayName("타인은 제보자의 1:1 판단 기록을 404로만 본다")
    void otherMemberCannotSeeOwnerTrace() throws Exception {
        Draft draft = complaintDraft(TriggerType.COMPLAINT_BATCH);
        ok(review(draft));
        long card = approvalCard(draft);
        currentMember.signIn(ROOM, MATE, false);

        MockHttpServletResponse response = trace(card);

        assertThat(response.getStatus()).isEqualTo(404);
        assertThat(JsonPath.<String>read(text(response), "$.code")).isEqualTo("RESOURCE_NOT_FOUND");
    }

    @Test
    @DisplayName("본인의 PRIVATE 판단 기록에는 create_rule_vote 단계가 그대로 남는다")
    void ownerKeepsRuleVoteStep() throws Exception {
        Draft draft = complaintDraft(TriggerType.COMPLAINT_BATCH);
        ok(review(draft));
        ok(respond(approvalId(requestApproval(draft)), draft));
        clock.setRoomNow(ROOM, BATCH);
        long publisher = runs.startPrivate(ROOM, TriggerType.COMPLAINT_BATCH, "publish-" + newKey(), ME);
        ok(createRuleVote(draft.withRun(publisher)));

        String body = ok(trace(privateReply(publisher)));

        assertThat(JsonPath.<List<String>>read(body, "$.steps[*].tool"))
                .containsExactly("create_rule_vote", "send_private_message");
        assertThat(JsonPath.<List<Integer>>read(body, "$.steps[*].sequence")).containsExactly(1, 2);
    }

    // ---------------------------------------------------------------------------
    // 팀 판단 기록
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("F-20: 데이터 패턴 제안을 검토한 팀 실행의 판단 기록에는 검토 결과만 담기고 제안 ID는 없다")
    void teamSeesDataPatternReview() throws Exception {
        Draft draft = dataDraft();
        gateway.reject("EVIDENCE_MISMATCH");
        ok(review(draft));

        String body = ok(trace(teamMessage(draft.runId())));

        assertReview(body, false, "EVIDENCE_MISMATCH");
        assertThat(JsonPath.<Map<String, Object>>read(body, "$"))
                .containsOnlyKeys("trigger", "steps", "finalAction", "review");
    }

    @Test
    @DisplayName("A078: 팀 판단 기록은 create_rule_vote(성공·거절)를 빼고 순번을 1부터 빈틈없이 다시 매긴다")
    void teamTraceDropsRuleVoteWithoutGap() throws Exception {
        Draft draft = dataDraft();
        ok(review(draft));
        // 배치 시각 전이라 거절되는 호출 한 번, 배치 시각에 성공하는 호출 한 번
        assertThat(createRuleVote(draft).getStatus()).isEqualTo(409);
        clock.setRoomNow(ROOM, BATCH);
        ok(createRuleVote(draft));
        long message = teamMessage(draft.runId());

        String body = ok(trace(message));

        assertThat(JsonPath.<List<String>>read(body, "$.steps[*].tool"))
                .containsExactly("review_proposal", "send_message");
        // 1, 4처럼 번호가 비면 숨긴 호출이 있다는 것이 드러난다
        assertThat(JsonPath.<List<Integer>>read(body, "$.steps[*].sequence")).containsExactly(1, 2);
        assertThat(body).doesNotContain("create_rule_vote", "투표");
    }

    @Test
    @DisplayName("A078: 팀 판단 기록의 finalAction은 create_rule_vote를 빼고 계산한다")
    void teamFinalActionIgnoresRuleVote() throws Exception {
        Draft draft = dataDraft();
        ok(review(draft));
        long message = teamMessage(draft.runId());
        clock.setRoomNow(ROOM, BATCH);
        ok(createRuleVote(draft));

        assertThat(JsonPath.<String>read(ok(trace(message)), "$.finalAction"))
                .isEqualTo("팀 대화에 요약을 올렸습니다.");
    }

    @Test
    @DisplayName("A078: 팀 실행에 고충 제안이 연결돼 있어도 review는 null이고 고충 출처가 드러나지 않는다")
    void teamNeverSeesComplaintReview() throws Exception {
        Draft draft = complaintDraft(TriggerType.COMPLAINT_BATCH);
        ok(review(draft));
        long teamRun = runs.start(ROOM, TriggerType.HOURLY, "hourly-linked");
        long message = teamMessage(teamRun);
        // 정상 API로는 생기지 않는 연결이다. 연결이 잘못 생겨도 팀에는 안 나가야 한다(teamView는 DATA_PATTERN만)
        jdbc.update("update rule_proposals set agent_run_id = ?", teamRun);

        String body = ok(trace(message));

        assertThat(JsonPath.<Object>read(body, "$.review")).isNull();
        assertThat(body).doesNotContainIgnoringCase("complaint").doesNotContainIgnoringCase("proposal-");
    }

    @Test
    @DisplayName("고충 제안을 게시한 뒤에도 팀 대화의 traceAvailable은 false이고 투표 메시지의 판단 기록은 404다")
    void publishedComplaintLeavesNoTraceForTeam() throws Exception {
        Draft draft = complaintDraft(TriggerType.COMPLAINT_BATCH);
        ok(review(draft));
        ok(respond(approvalId(requestApproval(draft)), draft));
        clock.setRoomNow(ROOM, BATCH);
        ok(createRuleVote(draft.withRun(
                runs.startPrivate(ROOM, TriggerType.COMPLAINT_BATCH, "publish-" + newKey(), ME))));
        currentMember.signIn(ROOM, MATE, false);

        String list = ok(perform(get("/api/v1/rooms/" + ROOM + "/messages")));

        assertThat(JsonPath.<List<Boolean>>read(list, "$.items[*].traceAvailable")).containsExactly(false);
        assertThat(trace(Long.parseLong(JsonPath.<String>read(list, "$.items[0].id"))).getStatus()).isEqualTo(404);
    }

    // ---------------------------------------------------------------------------
    // AI가 쓴 이유는 저장하지 않는다
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("PRIVATE 실행(정기 점검 트리거 포함)의 A105·A107 reasonSummary는 저장되지 않는다")
    void privateRunDropsAiReason() throws Exception {
        Draft draft = complaintDraft(TriggerType.HOURLY);
        ok(review(draft));
        long reply = privateReply(draft.runId());

        assertThat(storedReasons(draft.runId()))
                .containsExactly("규칙 초안을 독립 검토에 맡겼습니다.", "본인에게 1:1 답장을 보냈습니다.");
        assertThat(ok(trace(reply))).doesNotContain(AI_REASON);
    }

    @Test
    @DisplayName("고충 일괄 처리 실행의 A105·A107 reasonSummary는 저장되지 않는다")
    void complaintRunDropsAiReason() throws Exception {
        Draft draft = complaintDraft(TriggerType.COMPLAINT_BATCH);
        ok(review(draft));
        privateReply(draft.runId());

        assertThat(storedReasons(draft.runId()))
                .containsExactly("규칙 초안을 독립 검토에 맡겼습니다.", "본인에게 1:1 답장을 보냈습니다.");
    }

    @Test
    @DisplayName("팀 실행에서도 review_proposal·create_rule_vote·send_private_message의 AI 이유는 저장되지 않는다")
    void complaintToolsDropAiReasonInTeamRun() throws Exception {
        Draft draft = dataDraft();
        ok(review(draft));
        clock.setRoomNow(ROOM, BATCH);
        ok(createRuleVote(draft));
        // 팀 실행은 1:1 답장을 보낼 수 없다. 거절돼도 호출 기록은 남으므로 이유를 버려야 한다
        assertThat(sendPrivate(draft.runId()).getStatus()).isEqualTo(403);

        assertThat(storedReasons(draft.runId())).containsExactly("규칙 초안을 독립 검토에 맡겼습니다.",
                "팀 규칙 투표를 열었습니다.", "본인에게 1:1 답장을 보냈습니다.");
    }

    // ---------------------------------------------------------------------------
    // 준비·요청·단언 도우미
    // ---------------------------------------------------------------------------

    /** A106이 저장한 초안을 가리키는 값과 그 초안을 다루는 실행. */
    private record Draft(long proposalId, int version, String hash, long runId) {
        Draft withRun(long other) {
            return new Draft(proposalId, version, hash, other);
        }
    }

    // 분류(지각)까지 끝난 ME의 고충과, 그 제보자의 비공개 실행이 쓴 초안
    private Draft complaintDraft(TriggerType trigger) throws Exception {
        long source = jdbc.queryForObject("insert into messages (room_id, sequence, visibility, "
                + "private_member_id, sender_member_id, sender_kind, kind, body, created_at, updated_at) "
                + "values (?, 1, 'PRIVATE', ?, ?, 'MEMBER', 'CHAT', '시험용 원문', now(), now()) returning id",
                Long.class, ROOM, ME, ME);
        long complaint = jdbc.queryForObject("insert into complaints (room_id, reporter_member_id, "
                + "source_message_id, category, summary, status, created_at, updated_at) "
                + "values (?, ?, ?, 'ATTENDANCE', '시험용 요약', 'RECEIVED', now(), now()) returning id",
                Long.class, ROOM, ME, source);
        long run = runs.startPrivate(ROOM, trigger, "complaint-" + complaint, ME);
        return saved(run, call(PROPOSALS, draftBody(run, complaint)));
    }

    // 정기 점검(팀 실행)이 쓴 데이터 패턴 초안. 할 일 지연 2건이 근거다
    private Draft dataDraft() throws Exception {
        for (int i = 0; i < 2; i++) {
            long task = creation.createManual(ROOM, ME, new NewTaskCommand("시험 할 일", null,
                    NOW.plus(Duration.ofDays(1)), null, List.of(), 90, List.of("초안"), List.of(), null));
            jdbc.update("update tasks set due_at = ? where id = ?", Timestamp.from(NOW.minusSeconds(3600)), task);
        }
        long run = runs.start(ROOM, TriggerType.HOURLY, "hourly-data");
        return saved(run, call(PROPOSALS, draftBody(run, null)));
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
        body.put("options", List.of("찬성", "반대"));
        body.put("evidenceIds", List.of());
        return body;
    }

    private Draft saved(long runId, MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).as("A106 초안 저장").isEqualTo(201);
        String body = text(response);
        return new Draft(Long.parseLong(JsonPath.<String>read(body, "$.id")),
                JsonPath.<Integer>read(body, "$.version"), JsonPath.read(body, "$.contentHash"), runId);
    }

    // A104·A107·A108 본문. AI가 reasonSummary를 써 보낸 상황을 만든다
    private static Map<String, Object> key(Draft draft) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("roomId", String.valueOf(ROOM));
        body.put("runId", String.valueOf(draft.runId()));
        body.put("proposalId", String.valueOf(draft.proposalId()));
        body.put("version", draft.version());
        body.put("contentHash", draft.hash());
        body.put("reasonSummary", AI_REASON);
        return body;
    }

    private MockHttpServletResponse review(Draft draft) throws Exception {
        return call(PROPOSALS + "/" + draft.proposalId() + "/reviews", key(draft));
    }

    private MockHttpServletResponse createRuleVote(Draft draft) throws Exception {
        return call("/internal/v1/tools/create_rule_vote", key(draft));
    }

    private MockHttpServletResponse requestApproval(Draft draft) throws Exception {
        return call(PROPOSALS + "/" + draft.proposalId() + "/approval-requests", key(draft));
    }

    private long approvalId(MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).as("A108 승인 대기").isEqualTo(201);
        return Long.parseLong(JsonPath.<String>read(text(response), "$.id"));
    }

    // A108이 만든 확인 카드(제보자의 1:1 메시지)의 ID
    private long approvalCard(Draft draft) throws Exception {
        long approval = approvalId(requestApproval(draft));
        return jdbc.queryForObject("select id from messages where approval_id = ?", Long.class, approval);
    }

    private MockHttpServletResponse respond(long approvalId, Draft draft) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("proposalVersion", draft.version());
        body.put("contentHash", draft.hash());
        body.put("decision", "APPROVE");
        return perform(put("/api/v1/rooms/" + ROOM + "/approvals/me/" + approvalId + "/response")
                .header("Idempotency-Key", newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    private MockHttpServletResponse sendPrivate(long runId) throws Exception {
        return call("/internal/v1/tools/send_private_message", Map.of("roomId", String.valueOf(ROOM),
                "runId", String.valueOf(runId), "text", "시험용 답장", "reasonSummary", AI_REASON));
    }

    // A105로 보낸 1:1 답장의 ID
    private long privateReply(long runId) throws Exception {
        return Long.parseLong(JsonPath.<String>read(ok(sendPrivate(runId)), "$.id"));
    }

    // send_message로 올린 팀 메시지의 ID. 팀 실행의 판단 기록을 여는 입구다
    private long teamMessage(long runId) throws Exception {
        String sent = ok(call("/internal/v1/tools/send_message", Map.of("roomId", String.valueOf(ROOM),
                "runId", String.valueOf(runId), "kind", "SUMMARY", "text", "시험용 진행 요약",
                "reasonSummary", "팀 대화에 요약을 올렸습니다.")));
        return Long.parseLong(JsonPath.<String>read(sent, "$.id"));
    }

    private MockHttpServletResponse trace(long messageId) throws Exception {
        return perform(get("/api/v1/rooms/" + ROOM + "/messages/" + messageId + "/trace"));
    }

    private List<String> storedReasons(long runId) {
        return jdbc.queryForList("select reason_summary from agent_steps where run_id = ? order by sequence",
                String.class, runId);
    }

    // openapi ReviewSummary: passed, reasonCategory 두 항목만 있다
    private static void assertReview(String body, boolean passed, String category) {
        assertThat(JsonPath.<Object>read(body, "$.review")).as("review").isNotNull();
        Map<String, Object> review = JsonPath.read(body, "$.review");
        assertThat(review).containsOnlyKeys("passed", "reasonCategory")
                .containsEntry("passed", passed).containsEntry("reasonCategory", category);
    }

    private static String ok(MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).as(text(response)).isEqualTo(200);
        return text(response);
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

    private static String text(MockHttpServletResponse response) throws Exception {
        return response.getContentAsString(StandardCharsets.UTF_8);
    }
}
