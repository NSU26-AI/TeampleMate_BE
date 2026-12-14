/*
 * 규칙 투표 생성(A104 create_rule_vote)의 수용 기준을 고정하는 통합 테스트(이슈 #30 작업 8).
 * 기준: task-8-brief, 계획의 상태 전이 표, API 명세 A104와 6절·8절 6·7번, openapi ProposalKey·Vote,
 *       PRD F-13·F-20, CLAUDE.md 7절(검토·승인 없는 게시 금지, 이름 금지, 접수 직후 호출 금지, 원문·제보자 비노출).
 *
 * 무엇을 막으려는가
 *   - 검토나 제보자 승인 없이, 또는 배치 시각 전에 규칙이 팀에 올라가는 것
 *   - 같은 제안이 두 번 투표가 되는 것
 *   - 투표·메시지·판단 기록을 보고 고충에서 나온 제안인지 알게 되는 것
 *
 * 초안, 검토, 승인은 실제 A106·A107·A108·A077로 만든다. AI, A 도메인, 투표 엔진은 Fake다.
 * 방 시각은 서버 시계와 겹치지 않는 2027년으로 고정한다. 서버 시계(created_at)로 배치 시각을 계산하면 드러난다.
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
import com.teamplemate.complaint.port.FakeRoomSettingsPort;
import com.teamplemate.complaint.port.FakeRuleVotePort;
import com.teamplemate.conversation.port.FakePushPort;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.task.service.TaskCreationService;
import com.teamplemate.task.service.TaskCreationService.NewTaskCommand;
import jakarta.servlet.Filter;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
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
class RuleVoteApiTest {

    // 투표 엔진은 A 도메인이라 Fake로 대신하고, 몇 번 어떤 값으로 불렸는지 센다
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
    // 방 시각 2027-03-01 09:00(Asia/Seoul). 당일 21:00 배치는 BATCH다
    private static final Instant NOW = Instant.parse("2027-03-01T00:00:00Z");
    private static final Instant BATCH = Instant.parse("2027-03-01T12:00:00Z");
    private static final String TOOL = "/internal/v1/tools/create_rule_vote";
    private static final String PROPOSALS = "/internal/v1/rule-proposals";
    private static final String NAME = "시험팀원가";
    private static final String TEXT = "회의에 늦을 때는 10분 전에 팀 대화에 알리기";
    private static final List<String> OPTIONS = List.of("찬성", "반대");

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
    private final FakeRoomSettingsPort settings;

    @Autowired
    RuleVoteApiTest(WebApplicationContext context, JdbcTemplate jdbc, AgentRunService runs,
            TaskCreationService creation, FakeRoomClockPort clock, FakeCurrentMemberPort currentMember,
            FakeMemberNamePort names, FakeAttendancePort attendance, FakeReviewGatewayPort gateway, FakePushPort push,
            FakeRuleVotePort votes, FakeRoomSettingsPort settings) {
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
        this.settings = settings;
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
        settings.clear();
        for (long roomId : new long[] {ROOM, OTHER_ROOM}) {
            clock.setRoomNow(roomId, NOW);
            clock.setRoomZone(roomId, ZoneId.of("Asia/Seoul"));
            names.setNames(roomId, List.of(NAME));
        }
        attendance.setLate(ROOM, 2);
        currentMember.signIn(ROOM, ME, false);
    }

    // ---------------------------------------------------------------------------
    // 성공
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("승인된 고충 제안은 200 Vote를 돌려주고, 투표 포트를 24시간 마감으로 한 번 부르며, 응답에 출처·고충 정보가 없다")
    void publishesApprovedComplaint() throws Exception {
        Draft draft = approvedDraft();
        clock.setRoomNow(ROOM, BATCH);

        MockHttpServletResponse response = publish(draft);

        assertThat(response.getStatus()).isEqualTo(200);
        Map<String, Object> body = JsonPath.read(text(response), "$");
        assertThat(body).containsOnlyKeys("id", "roomId", "kind", "title", "status", "closesAt", "options",
                "myOptionId", "winningOptionId", "needsOwnerResolution");
        assertThat(body).containsEntry("id", "1").containsEntry("roomId", "1").containsEntry("kind", "TEAM_RULE")
                .containsEntry("title", TEXT).containsEntry("status", "OPEN").containsEntry("myOptionId", null)
                .containsEntry("winningOptionId", null).containsEntry("needsOwnerResolution", false);
        assertThat(OffsetDateTime.parse((String) body.get("closesAt")).toInstant())
                .isEqualTo(BATCH.plus(Duration.ofHours(24)));
        assertThat(JsonPath.<List<String>>read(text(response), "$.options[*].label")).isEqualTo(OPTIONS);
        assertThat(JsonPath.<List<String>>read(text(response), "$.options[*].action"))
                .containsOnly("ADOPT_RULE");
        assertThat(JsonPath.<List<Integer>>read(text(response), "$.options[*].count")).containsOnly(0);
        assertThat(text(response)).doesNotContainIgnoringCase("complaint").doesNotContainIgnoringCase("source")
                .doesNotContainIgnoringCase("reporter");
        assertThat(votes.calls()).containsExactly(new FakeRuleVotePort.Call(ROOM, draft.proposalId(), TEXT, OPTIONS,
                BATCH.plus(Duration.ofHours(24))));
    }

    @Test
    @DisplayName("게시하면 고충·제안이 PUBLISHED가 되고 투표 ID와 방 시각 closed_at이 남는다")
    void storesPublishedState() throws Exception {
        Draft draft = approvedDraft();
        Instant publishedAt = BATCH.plusSeconds(90);
        clock.setRoomNow(ROOM, publishedAt);

        assertThat(publish(draft).getStatus()).isEqualTo(200);

        assertStates("PUBLISHED");
        Map<String, Object> proposal = jdbc.queryForMap("select published_vote_id, closed_at from rule_proposals");
        assertThat(proposal.get("published_vote_id")).isEqualTo(1L);
        assertThat(proposal.get("closed_at")).as("RuleProposal.close(게시 시각)").isNotNull();
        assertThat(((Timestamp) proposal.get("closed_at")).toInstant()).isEqualTo(publishedAt);
    }

    @Test
    @DisplayName("팀 VOTE 메시지 1건이 실행 ID 없이 저장되어 팀에 알리고, 판단 기록은 열 수 없다(404)")
    void postsTeamMessageWithoutTrace() throws Exception {
        Draft draft = approvedDraft();
        clock.setRoomNow(ROOM, BATCH);
        push.clear();

        assertThat(publish(draft).getStatus()).isEqualTo(200);

        List<Map<String, Object>> sent = jdbc.queryForList("select * from messages where visibility = 'TEAM'");
        assertThat(sent).hasSize(1);
        assertThat(sent.getFirst()).containsEntry("kind", "VOTE").containsEntry("room_id", ROOM)
                .containsEntry("vote_id", 1L).containsEntry("agent_run_id", null)
                .containsEntry("sender_member_id", null).containsEntry("approval_id", null)
                .containsEntry("reply_to_id", null).containsEntry("private_member_id", null);
        assertThat(push.teamCalls()).hasSize(1);
        assertThat(push.memberCalls()).isEmpty();

        currentMember.signIn(ROOM, MATE, false);
        String team = text(perform(get("/api/v1/rooms/" + ROOM + "/messages")));
        assertThat(JsonPath.<List<Boolean>>read(team, "$.items[*].traceAvailable")).containsExactly(false);
        assertError(perform(get("/api/v1/rooms/" + ROOM + "/messages/" + sent.getFirst().get("id") + "/trace")),
                404, "RESOURCE_NOT_FOUND");
    }

    @Test
    @DisplayName("데이터 패턴 제안은 승인 없이 게시하고, 팀 메시지는 고충 제안의 것과 발신자·종류·본문·실행 ID가 똑같다")
    void dataPatternLooksSameAsComplaint() throws Exception {
        // 고충 제안을 먼저 게시한다
        Draft complaint = approvedDraft();
        clock.setRoomNow(ROOM, BATCH);
        MockHttpServletResponse first = publish(complaint);
        assertThat(first.getStatus()).isEqualTo(200);

        // 같은 문구의 데이터 패턴 제안을 다음 날 게시한다
        clock.setRoomNow(ROOM, NOW.plus(Duration.ofDays(1)));
        Draft data = passedDataDraft();
        clock.setRoomNow(ROOM, BATCH.plus(Duration.ofDays(1)));
        MockHttpServletResponse second = publishData(data);

        assertThat(second.getStatus()).isEqualTo(200);
        assertThat(JsonPath.<Map<String, Object>>read(text(second), "$").keySet())
                .isEqualTo(JsonPath.<Map<String, Object>>read(text(first), "$").keySet());
        assertThat(count("proposal_approvals")).isOne();
        List<Map<String, Object>> sent = jdbc.queryForList("select sender_kind, sender_member_id, kind, body, "
                + "agent_run_id from messages where visibility = 'TEAM' order by sequence");
        assertThat(sent).hasSize(2);
        assertThat(sent.get(1)).isEqualTo(sent.get(0));
        assertThat(column("select status from rule_proposals where source = 'DATA_PATTERN'")).isEqualTo("PUBLISHED");
        assertThat(count("rule_proposals where source = 'DATA_PATTERN' and closed_at is not null")).isOne();
    }

    @Test
    @DisplayName("create_rule_vote는 쓰기 도구로 판단 기록에 남는다(쓰기 3회 한도에 포함)")
    void recordedAsWriteTool() throws Exception {
        Draft draft = approvedDraft();
        clock.setRoomNow(ROOM, BATCH);
        long run = publishRun(ME);

        assertThat(call(TOOL, key(draft.withRun(run))).getStatus()).isEqualTo(200);

        List<Map<String, Object>> steps =
                jdbc.queryForList("select tool_name, is_write, result_code from agent_steps where run_id = ?", run);
        assertThat(steps).containsExactly(
                Map.of("tool_name", "create_rule_vote", "is_write", true, "result_code", "OK"));
    }

    @Test
    @DisplayName("게시한 뒤 제보자는 A074·A075에서 PUBLISHED와 resultVoteId를 보고 approvalId는 null이다")
    void reporterSeesResultVote() throws Exception {
        Draft draft = approvedDraft();
        clock.setRoomNow(ROOM, BATCH);
        String voteId = JsonPath.read(text(published(publish(draft))), "$.id");

        String mine = "/api/v1/rooms/" + ROOM + "/complaints/me";
        String list = text(perform(get(mine)));
        String complaintId = JsonPath.read(list, "$[0].id");
        String one = text(perform(get(mine + "/" + complaintId)));

        assertThat(JsonPath.<String>read(one, "$.status")).isEqualTo("PUBLISHED");
        assertThat(JsonPath.<String>read(one, "$.resultVoteId")).isEqualTo(voteId);
        assertThat(JsonPath.<Object>read(one, "$.approvalId")).isNull();
        assertThat(JsonPath.<String>read(list, "$[0].resultVoteId")).isEqualTo(voteId);
    }

    // ---------------------------------------------------------------------------
    // 검토·승인 없는 게시 거절
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("검토 전(DRAFT)과 검토 실패(REVIEW_FAILED) 제안은 409 INVALID_STATE이고 투표가 없다")
    void rejectsWithoutReview() throws Exception {
        Draft draft = draftOnly();
        clock.setRoomNow(ROOM, BATCH);
        assertError(publish(draft), 409, "INVALID_STATE");

        gateway.reject("TARGETING");
        assertThat(review(draft).getStatus()).isEqualTo(200);
        assertError(publish(draft), 409, "INVALID_STATE");

        assertNotPublished();
    }

    @Test
    @DisplayName("상태가 APPROVED여도 검토 통과 기록이 없거나 해시가 다르면 409이고 투표가 없다")
    void rejectsWithoutReviewRecord() throws Exception {
        Draft draft = approvedDraft();
        clock.setRoomNow(ROOM, BATCH);

        jdbc.update("update proposal_reviews set content_hash = ?", "1".repeat(64));
        assertError(publish(draft), 409, "INVALID_STATE");
        jdbc.update("delete from proposal_reviews");
        assertError(publish(draft), 409, "INVALID_STATE");

        assertNotPublished();
    }

    @Test
    @DisplayName("검토만 통과한 고충 제안(승인 요청 전)과 답을 기다리는 제안(PENDING)은 409이고 투표가 없다")
    void rejectsWithoutApproval() throws Exception {
        Draft draft = passedDraft();
        clock.setRoomNow(ROOM, BATCH);
        assertError(publish(draft), 409, "INVALID_STATE");

        clock.setRoomNow(ROOM, NOW);
        approvalId(requestApproval(draft));
        clock.setRoomNow(ROOM, BATCH);
        assertError(publish(draft), 409, "INVALID_STATE");

        assertNotPublished();
    }

    @Test
    @DisplayName("상태가 APPROVED여도 승인 기록이 없거나 해시가 다르면 409이고 투표가 없다")
    void rejectsWithoutApprovalRecord() throws Exception {
        Draft draft = approvedDraft();
        clock.setRoomNow(ROOM, BATCH);

        jdbc.update("update proposal_approvals set content_hash = ?", "1".repeat(64));
        assertError(publish(draft), 409, "INVALID_STATE");
        jdbc.update("update messages set approval_id = null");
        jdbc.update("delete from proposal_approvals");
        assertError(publish(draft), 409, "INVALID_STATE");

        assertNotPublished();
    }

    @Test
    @DisplayName("제보자가 거절한(REJECTED) 제안은 409 INVALID_STATE이고 투표가 없다")
    void rejectsRejected() throws Exception {
        Draft draft = passedDraft();
        long approval = approvalId(requestApproval(draft));
        assertThat(respond(approval, draft, "REJECT").getStatus()).isEqualTo(200);
        clock.setRoomNow(ROOM, BATCH);

        assertError(publish(draft), 409, "INVALID_STATE");

        assertNotPublished();
    }

    @Test
    @DisplayName("24시간 동안 답이 없어 EXPIRED가 된 제안은 409 INVALID_STATE이고 투표가 없다")
    void rejectsExpired() throws Exception {
        Draft draft = passedDraft();
        long approval = approvalId(requestApproval(draft));
        clock.setRoomNow(ROOM, BATCH.plus(Duration.ofDays(1)));
        assertThat(perform(get("/api/v1/rooms/" + ROOM + "/approvals/me/" + approval)).getStatus()).isEqualTo(200);

        assertError(publish(draft), 409, "INVALID_STATE");

        assertNotPublished();
    }

    @Test
    @DisplayName("기한이 지났지만 아직 PENDING으로 저장된 승인도 409이고 투표가 없다")
    void rejectsStalePending() throws Exception {
        Draft draft = passedDraft();
        approvalId(requestApproval(draft));
        clock.setRoomNow(ROOM, BATCH.plus(Duration.ofDays(1)));

        assertThat(publish(draft).getStatus()).isEqualTo(409);

        assertNotPublished();
    }

    @Test
    @DisplayName("요청의 버전이나 해시가 지금 초안과 다르면 409 APPROVAL_VERSION_MISMATCH이고 투표가 없다")
    void rejectsStaleKey() throws Exception {
        Draft draft = approvedDraft();
        clock.setRoomNow(ROOM, BATCH);
        long run = publishRun(ME);

        assertError(call(TOOL, with(key(draft.withRun(run)), "version", 2)), 409, "APPROVAL_VERSION_MISMATCH");
        assertError(call(TOOL, with(key(draft.withRun(run)), "contentHash", "0".repeat(64))), 409,
                "APPROVAL_VERSION_MISMATCH");

        assertNotPublished();
    }

    // ---------------------------------------------------------------------------
    // 게시 시각(고충 배치)
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("승인한 날 배치 시각(21:00) 1초 전에는 409 INVALID_STATE, 21:00부터는 게시한다")
    void complaintWaitsForBatch() throws Exception {
        Draft draft = approvedDraft();
        clock.setRoomNow(ROOM, BATCH.minusSeconds(1));
        assertError(publish(draft), 409, "INVALID_STATE");
        assertNotPublished();

        clock.setRoomNow(ROOM, BATCH);
        assertThat(publish(draft).getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("배치 기준은 승인 응답 시각이다. 21:00 이후에 승인하면 다음 날 21:00까지 409다")
    void lateApprovalWaitsForNextDay() throws Exception {
        Draft draft = passedDraft();
        long approval = approvalId(requestApproval(draft));
        clock.setRoomNow(ROOM, BATCH.plusSeconds(60));
        assertThat(respond(approval, draft, "APPROVE").getStatus()).isEqualTo(200);

        clock.setRoomNow(ROOM, BATCH.plusSeconds(120));
        assertError(publish(draft), 409, "INVALID_STATE");
        clock.setRoomNow(ROOM, BATCH.plus(Duration.ofDays(1)).minusSeconds(1));
        assertError(publish(draft), 409, "INVALID_STATE");
        assertNotPublished();

        clock.setRoomNow(ROOM, BATCH.plus(Duration.ofDays(1)));
        assertThat(publish(draft).getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("배치 시각은 방 설정 값을 쓴다(18:00으로 바꾼 방)")
    void usesRoomBatchTime() throws Exception {
        settings.setComplaintBatchTime(ROOM, LocalTime.of(18, 0));
        Draft draft = approvedDraft();
        Instant six = Instant.parse("2027-03-01T09:00:00Z");

        clock.setRoomNow(ROOM, six.minusSeconds(1));
        assertError(publish(draft), 409, "INVALID_STATE");
        clock.setRoomNow(ROOM, six);
        assertThat(publish(draft).getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("데이터 패턴 제안의 배치 기준은 검토 통과 시각(방 시각)이다")
    void dataPatternWaitsForBatchAfterReview() throws Exception {
        Draft draft = passedDataDraft();
        clock.setRoomNow(ROOM, BATCH.minusSeconds(1));
        assertError(publishData(draft), 409, "INVALID_STATE");
        assertNotPublished();

        clock.setRoomNow(ROOM, BATCH);
        assertThat(publishData(draft).getStatus()).isEqualTo(200);
    }

    // 멈춰 있던 옛 초안이 새 제안과 나란히 팀에 올라가는 것을 막는다
    @Test
    @DisplayName("같은 방에 더 새로운 데이터 패턴 제안이 있으면 옛 데이터 패턴 제안은 409 INVALID_STATE이고 투표가 없다")
    void rejectsOldDataPattern() throws Exception {
        Draft old = passedDataDraft();
        // 게시를 기다리는 제안이 새 초안을 막는 기간(14일)이 지난 뒤 새 초안을 만든다
        Instant later = NOW.plus(Duration.ofDays(15));
        clock.setRoomNow(ROOM, later);
        long run = runs.start(ROOM, TriggerType.HOURLY, "hourly-data-later");
        Draft newer = saved(run, call(PROPOSALS, draftBody(run, null)));
        assertThat(review(newer).getStatus()).isEqualTo(200);
        clock.setRoomNow(ROOM, BATCH.plus(Duration.ofDays(15)));

        assertError(publishData(old), 409, "INVALID_STATE");
        assertNotPublished();

        assertThat(publishData(newer).getStatus()).isEqualTo(200);
    }

    // 검토에 실패해 보류됐거나 오래 멈춘 새 초안 때문에 통과한 옛 제안이 영영 막히지 않게 한다
    @Test
    @DisplayName("더 새로운 데이터 패턴 제안이 보류(HELD)·거절·만료됐거나 1시간 넘게 멈춘 초안이면 옛 제안을 게시한다")
    void deadNewerDataPatternDoesNotBlock() throws Exception {
        for (String dead : List.of("HELD", "REJECTED", "EXPIRED", "DRAFT", "REVIEW_FAILED")) {
            reset();
            Draft old = passedDataDraft();
            insertNewerDataPattern(dead, BATCH.minus(Duration.ofHours(1)));
            clock.setRoomNow(ROOM, BATCH);

            assertThat(publishData(old).getStatus()).as(dead).isEqualTo(200);
        }
    }

    @Test
    @DisplayName("더 새로운 데이터 패턴 제안이 게시 대기·게시됨·1시간 안의 초안이면 옛 제안은 409다")
    void liveNewerDataPatternBlocks() throws Exception {
        for (String live : List.of("REVIEW_PASSED", "PUBLISHED", "DRAFT", "REVIEW_FAILED")) {
            reset();
            Draft old = passedDataDraft();
            insertNewerDataPattern(live, BATCH.minus(Duration.ofHours(1)).plusSeconds(1));
            clock.setRoomNow(ROOM, BATCH);

            assertThat(publishData(old).getStatus()).as(live).isEqualTo(409);
            assertThat(votes.calls()).as(live).isEmpty();
        }
    }

    // 나중에 만든 데이터 패턴 제안 행을 원하는 상태로 바로 넣는다. draftedAt은 방 시각이다
    private void insertNewerDataPattern(String status, Instant draftedAt) {
        jdbc.update("insert into rule_proposals (room_id, source, agent_run_id, version, text, options, "
                + "content_hash, status, evidence_snapshot, drafted_at, created_at, updated_at) "
                + "select room_id, source, agent_run_id, version, text, options, content_hash, ?, "
                + "evidence_snapshot, ?, now(), now() from rule_proposals order by id limit 1",
                status, Timestamp.from(draftedAt));
    }

    @Test
    @DisplayName("초안이 배치 전이어도 검토 통과가 21:00 이후면 데이터 패턴 제안은 다음 날 배치에 게시한다")
    void dataPatternUsesReviewTimeNotDraftTime() throws Exception {
        Draft draft = dataDraft();
        clock.setRoomNow(ROOM, BATCH.plusSeconds(60));
        assertThat(review(draft).getStatus()).isEqualTo(200);

        clock.setRoomNow(ROOM, BATCH.plusSeconds(120));
        assertError(publishData(draft), 409, "INVALID_STATE");
        assertNotPublished();

        clock.setRoomNow(ROOM, BATCH.plus(Duration.ofDays(1)));
        assertThat(publishData(draft).getStatus()).isEqualTo(200);
    }

    // ---------------------------------------------------------------------------
    // 트리거·권한·요청 형식
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("접수 직후의 실행(REPLY 등 고충 처리·정기 점검이 아닌 트리거)은 403 FORBIDDEN이고 투표가 없다")
    void rejectsOtherTriggers() throws Exception {
        Draft draft = approvedDraft();
        clock.setRoomNow(ROOM, BATCH);

        for (TriggerType trigger : TriggerType.values()) {
            if (trigger == TriggerType.COMPLAINT_BATCH || trigger == TriggerType.HOURLY) {
                continue;
            }
            long run = runs.startPrivate(ROOM, trigger, "other-" + trigger, ME);
            assertError(call(TOOL, key(draft.withRun(run))), 403, "FORBIDDEN");
        }

        assertNotPublished();
    }

    // 다른 팀원의 비공개 대화에서 도는 실행이 남의 고충 제안을 게시하면 제보 사실이 그 대화에 드러난다
    @Test
    @DisplayName("다른 팀원의 비공개 실행은 고충 제안을 게시할 수 없고(403), 팀 실행은 게시한다")
    void rejectsOtherMembersPrivateRun() throws Exception {
        Draft draft = approvedDraft();
        clock.setRoomNow(ROOM, BATCH);

        assertError(call(TOOL, key(draft.withRun(publishRun(ME + 1)))), 403, "FORBIDDEN");
        assertNotPublished();

        long teamRun = runs.start(ROOM, TriggerType.HOURLY, "hourly-publish");
        assertThat(call(TOOL, key(draft.withRun(teamRun))).getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("데이터 패턴 제안은 비공개 실행에서 게시할 수 없다(403)")
    void rejectsPrivateRunForDataPattern() throws Exception {
        Draft draft = passedDataDraft();
        clock.setRoomNow(ROOM, BATCH);

        assertError(call(TOOL, key(draft.withRun(publishRun(ME)))), 403, "FORBIDDEN");
        assertNotPublished();
    }

    @Test
    @DisplayName("팀원 이름·닉네임이 문구나 선택지에 있으면 400이고 투표가 없다(게시 시점의 이름 목록으로 다시 검사)")
    void rejectsMemberName() throws Exception {
        Draft draft = approvedDraft();
        clock.setRoomNow(ROOM, BATCH);

        // 초안을 쓴 뒤 누군가 이 낱말을 닉네임으로 바꾼 상황
        for (String nickname : new String[] {"회의", "반대"}) {
            names.setNames(ROOM, List.of(NAME, nickname));
            assertError(publish(draft), 400, "VALIDATION_ERROR");
        }

        assertNotPublished();
    }

    @Test
    @DisplayName("이름 목록을 읽지 못하면 503 DEPENDENCY_UNAVAILABLE이고 게시하지 않는다")
    void rejectsWhenNamesUnavailable() throws Exception {
        Draft draft = approvedDraft();
        clock.setRoomNow(ROOM, BATCH);
        names.makeUnavailable();

        assertError(publish(draft), 503, "DEPENDENCY_UNAVAILABLE");

        assertNotPublished();
    }

    @Test
    @DisplayName("없는 제안·다른 방 제안은 404, 다른 방 실행은 403 INVALID_RUN_CAPABILITY다")
    void hidesOtherRoomResources() throws Exception {
        Draft draft = approvedDraft();
        clock.setRoomNow(ROOM, BATCH);
        long otherRun = runs.start(OTHER_ROOM, TriggerType.HOURLY, "other-room");

        Map<String, Object> missing = key(draft.withRun(publishRun(ME)));
        missing.put("proposalId", String.valueOf(draft.proposalId() + 100));
        assertError(call(TOOL, missing), 404, "RESOURCE_NOT_FOUND");
        Map<String, Object> crossRoom = with(key(draft.withRun(otherRun)), "roomId", String.valueOf(OTHER_ROOM));
        assertError(call(TOOL, crossRoom), 404, "RESOURCE_NOT_FOUND");
        assertError(call(TOOL, key(draft.withRun(otherRun))), 403, "INVALID_RUN_CAPABILITY");
        assertNotPublished();

        // 대조군: 같은 제안이 올바른 방과 실행에서는 게시된다(위 404가 없는 경로 때문이 아니다)
        assertThat(publish(draft).getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("서비스 토큰과 Idempotency-Key가 필수이고 미정의 필드(passed 등)는 400이다")
    void validatesRequest() throws Exception {
        Draft draft = approvedDraft();
        clock.setRoomNow(ROOM, BATCH);
        Map<String, Object> body = key(draft.withRun(publishRun(ME)));
        String content = json.writeValueAsString(body);

        assertThat(perform(post(TOOL).header("Idempotency-Key", newKey())
                .contentType(MediaType.APPLICATION_JSON).content(content)).getStatus()).isEqualTo(401);
        assertError(perform(post(TOOL).header("Authorization", "Bearer " + TOKEN)
                .contentType(MediaType.APPLICATION_JSON).content(content)), 400, "VALIDATION_ERROR");
        assertError(call(TOOL, with(body, "passed", true)), 400, "VALIDATION_ERROR");

        assertNotPublished();
    }

    // ---------------------------------------------------------------------------
    // 한 번만 게시·롤백
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("이미 게시한 제안을 다시 게시하면 409 INVALID_STATE이고 투표와 메시지는 1건이다")
    void publishesOnlyOnce() throws Exception {
        Draft draft = approvedDraft();
        clock.setRoomNow(ROOM, BATCH);
        published(publish(draft));

        assertError(publish(draft), 409, "INVALID_STATE");

        assertThat(votes.calls()).hasSize(1);
        assertThat(count("messages where kind = 'VOTE'")).isOne();
    }

    @RepeatedTest(5)
    @DisplayName("게시 요청 두 개가 동시에 오면 하나만 200, 다른 하나는 409이고 투표와 메시지는 1건이다")
    void concurrentPublish() throws Exception {
        Draft draft = approvedDraft();
        clock.setRoomNow(ROOM, BATCH);
        List<Draft> requests = List.of(draft.withRun(publishRun(ME)), draft.withRun(publishRun(ME)));
        CountDownLatch start = new CountDownLatch(1);

        List<MockHttpServletResponse> responses = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(requests.size())) {
            List<Future<MockHttpServletResponse>> results = requests.stream().map(request -> pool.submit(() -> {
                start.await();
                return call(TOOL, key(request));
            })).toList();
            start.countDown();
            for (Future<MockHttpServletResponse> result : results) {
                responses.add(result.get());
            }
        }

        assertThat(responses).extracting(MockHttpServletResponse::getStatus).containsExactlyInAnyOrder(200, 409);
        assertThat(votes.calls()).hasSize(1);
        assertThat(count("messages where kind = 'VOTE'")).isOne();
        assertStates("PUBLISHED");
    }

    @Test
    @DisplayName("투표 포트가 실패하면 상태·투표 ID·closed_at·메시지·알림이 모두 남지 않고, 복구 뒤 다시 게시할 수 있다")
    void rollsBackWhenVotePortFails() throws Exception {
        Draft draft = approvedDraft();
        clock.setRoomNow(ROOM, BATCH);
        push.clear();
        votes.failWith(new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE));

        assertError(publish(draft), 503, "DEPENDENCY_UNAVAILABLE");

        assertThat(votes.calls()).hasSize(1);
        assertStates("APPROVED");
        assertThat(count("rule_proposals where published_vote_id is not null or closed_at is not null")).isZero();
        assertThat(count("messages where visibility = 'TEAM' or vote_id is not null")).isZero();
        assertThat(push.teamCalls()).isEmpty();

        votes.clear();
        assertThat(publish(draft).getStatus()).isEqualTo(200);
        assertStates("PUBLISHED");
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

    // 검토 전(DRAFT)의 고충 초안
    private Draft draftOnly() throws Exception {
        long complaint = complaint(ME);
        long run = runs.startPrivate(ROOM, TriggerType.COMPLAINT_BATCH, "complaint-" + complaint, ME);
        return saved(run, call(PROPOSALS, draftBody(run, complaint)));
    }

    private Draft passedDraft() throws Exception {
        Draft draft = draftOnly();
        assertThat(review(draft).getStatus()).as("A107 검토").isEqualTo(200);
        return draft;
    }

    // NOW(09:00)에 제보자가 승인까지 마친 고충 초안. 첫 배치는 BATCH다
    private Draft approvedDraft() throws Exception {
        Draft draft = passedDraft();
        long approval = approvalId(requestApproval(draft));
        assertThat(respond(approval, draft, "APPROVE").getStatus()).as("A077 승인").isEqualTo(200);
        return draft;
    }

    // 검토 전의 데이터 패턴 초안(할 일 지연 근거)
    private Draft dataDraft() throws Exception {
        overdueTask();
        overdueTask();
        long run = runs.start(ROOM, TriggerType.HOURLY, "hourly-data");
        return saved(run, call(PROPOSALS, draftBody(run, null)));
    }

    private Draft passedDataDraft() throws Exception {
        Draft draft = dataDraft();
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

    // 게시는 승인 때 멈춘 실행이 아니라 다음 배치의 새 실행이 한다
    private long publishRun(long reporter) {
        return runs.startPrivate(ROOM, TriggerType.COMPLAINT_BATCH, "publish-" + newKey(), reporter);
    }

    // 고충 제안 게시: 제보자의 비공개 고충 처리 실행
    private MockHttpServletResponse publish(Draft draft) throws Exception {
        return call(TOOL, key(draft.withRun(publishRun(ME))));
    }

    // 데이터 패턴 제안 게시: 팀 정기 점검 실행
    private MockHttpServletResponse publishData(Draft draft) throws Exception {
        return call(TOOL, key(draft.withRun(runs.start(ROOM, TriggerType.HOURLY, "publish-" + newKey()))));
    }

    private static MockHttpServletResponse published(MockHttpServletResponse response) {
        assertThat(response.getStatus()).as("A104 게시").isEqualTo(200);
        return response;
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

    private MockHttpServletResponse review(Draft draft) throws Exception {
        return call(PROPOSALS + "/" + draft.proposalId() + "/reviews", key(draft));
    }

    private MockHttpServletResponse requestApproval(Draft draft) throws Exception {
        return call(PROPOSALS + "/" + draft.proposalId() + "/approval-requests", key(draft));
    }

    private long approvalId(MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).as("A108 승인 대기").isEqualTo(201);
        return Long.parseLong(JsonPath.<String>read(text(response), "$.id"));
    }

    private MockHttpServletResponse respond(long approvalId, Draft draft, String decision) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("proposalVersion", draft.version());
        body.put("contentHash", draft.hash());
        body.put("decision", decision);
        return perform(put("/api/v1/rooms/" + ROOM + "/approvals/me/" + approvalId + "/response")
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

    private void assertStates(String status) {
        assertThat(column("select status from complaints")).as("고충 상태").isEqualTo(status);
        assertThat(column("select status from rule_proposals")).as("제안 상태").isEqualTo(status);
    }

    // 투표, 팀 메시지, 게시 흔적이 하나도 없어야 한다
    private void assertNotPublished() {
        assertThat(votes.calls()).isEmpty();
        assertThat(count("rule_proposals where status = 'PUBLISHED' or published_vote_id is not null")).isZero();
        assertThat(count("complaints where status = 'PUBLISHED'")).isZero();
        assertThat(count("messages where visibility = 'TEAM' or vote_id is not null")).isZero();
    }

    private String column(String sql) {
        return jdbc.queryForObject(sql, String.class);
    }

    private long count(String fromAndWhere) {
        return jdbc.queryForObject("select count(*) from " + fromAndWhere, Long.class);
    }

    private static String text(MockHttpServletResponse response) throws Exception {
        return response.getContentAsString(StandardCharsets.UTF_8);
    }

    private static void assertError(MockHttpServletResponse response, int status, String code) throws Exception {
        assertThat(response.getStatus()).isEqualTo(status);
        // 없는 경로의 404는 본문이 비어 있다. 파싱 예외가 아니라 단언 실패로 드러나게 먼저 확인한다
        assertThat(text(response)).as("오류 본문").isNotEmpty();
        assertThat(JsonPath.<String>read(text(response), "$.code")).isEqualTo(code);
    }
}
