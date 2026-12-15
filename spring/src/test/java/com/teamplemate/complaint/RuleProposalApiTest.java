/*
 * 1:1 답장(A105)과 근거를 확인하는 규칙 초안 저장(A106)의 수용 기준을 고정하는 통합 테스트(이슈 #30 작업 5).
 * 기준: task-5-brief, API 명세 A105·A106과 6절, openapi PrivateReplyInput·Message·ProposalDraftInput·Proposal,
 *       PRD F-13, CLAUDE.md 7절(원문 비노출, 이름 금지, 쓰기 3회, 확인된 근거만).
 *
 * 준비 방식: 고충·메시지·분류 결과는 SQL로 넣고, 실행은 AgentRunService로 만든다.
 * A 도메인(출석, 방 설정, 팀원 이름)은 Fake다. 본문과 이름은 모두 시험용 가짜 값이다.
 * NOW 는 서울 시간 2026-12-14 09:00 이다.
 */
package com.teamplemate.complaint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.jayway.jsonpath.JsonPath;
import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.agentrun.service.RunOutcome;
import com.teamplemate.agentrun.service.TriggerType;
import com.teamplemate.complaint.port.AttendancePort;
import com.teamplemate.complaint.port.FakeAttendancePort;
import com.teamplemate.complaint.port.FakeMemberNamePort;
import com.teamplemate.complaint.port.FakeRoomSettingsPort;
import com.teamplemate.conversation.port.FakePushPort;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.task.port.AssigneeCandidatePort.AssigneeProfile;
import com.teamplemate.task.port.FakeAssigneeCandidatePort;
import com.teamplemate.task.service.TaskAssignmentService;
import com.teamplemate.task.service.TaskCreationService;
import com.teamplemate.task.service.TaskCreationService.NewTaskCommand;
import jakarta.servlet.Filter;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.CountDownLatch;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.ParameterizedTest;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
@TestPropertySource(properties = "teamplemate.internal.service-token=" + RuleProposalApiTest.TOKEN)
class RuleProposalApiTest {

    static final String TOKEN = "test-internal-service-token";

    private static final long ROOM = 1L;
    private static final long OTHER_ROOM = 2L;
    private static final long ME = 10L;
    private static final long MATE = 11L;
    private static final long THIRD = 12L;
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 14);
    // 서울 2026-12-15 21:00 (하루 뒤의 배치 시각)
    private static final Instant TOMORROW_BATCH = Instant.parse("2026-12-15T12:00:00Z");
    private static final String PROPOSALS = "/internal/v1/rule-proposals";
    private static final String PRIVATE_REPLY = "/internal/v1/tools/send_private_message";
    private static final String RAW = "시험용 원문 secret-raw-complaint-9b2e";
    private static final String RAW_MARKER = "secret-raw-complaint-9b2e";
    private static final String NAME = "시험팀원가";
    private static final String TEXT = "회의에 늦을 때는 10분 전에 팀 대화에 알리기";
    private static final List<String> OPTIONS = List.of("찬성", "반대");
    private static final String REPLY = "확인해 보고 알려 드릴게요.";

    private final JsonMapper json = new JsonMapper();
    private final MockMvc mvc;
    private final WebApplicationContext context;
    private final JdbcTemplate jdbc;
    private final AgentRunService runs;
    private final TaskCreationService creation;
    private final TaskAssignmentService assignments;
    private final FakeRoomClockPort clock;
    private final FakeAssigneeCandidatePort candidates;
    private final FakePushPort push;
    private final FakeMemberNamePort names;
    private final FakeAttendancePort attendance;
    private final FakeRoomSettingsPort settings;
    private final TransactionTemplate transaction;

    @Autowired
    RuleProposalApiTest(WebApplicationContext context, JdbcTemplate jdbc, AgentRunService runs,
            TaskCreationService creation, TaskAssignmentService assignments, FakeRoomClockPort clock,
            FakeAssigneeCandidatePort candidates, FakePushPort push, FakeMemberNamePort names,
            FakeAttendancePort attendance, FakeRoomSettingsPort settings, PlatformTransactionManager transactions) {
        this.transaction = new TransactionTemplate(transactions);
        this.context = context;
        this.mvc = mockMvcWithFilters(context);
        this.jdbc = jdbc;
        this.runs = runs;
        this.creation = creation;
        this.assignments = assignments;
        this.clock = clock;
        this.candidates = candidates;
        this.push = push;
        this.names = names;
        this.attendance = attendance;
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
        candidates.clear();
        push.clear();
        names.clear();
        attendance.clear();
        settings.clear();
        for (long roomId : new long[] {ROOM, OTHER_ROOM}) {
            clock.setRoomNow(roomId, NOW);
            clock.setRoomZone(roomId, ZoneId.of("Asia/Seoul"));
            candidates.setProfiles(roomId, List.of(
                    new AssigneeProfile(ME, Set.of(), 3000, false),
                    new AssigneeProfile(MATE, Set.of(), 3000, false),
                    new AssigneeProfile(THIRD, Set.of(), 3000, false)));
            names.setNames(roomId, List.of(NAME));
        }
    }

    // ---------------------------------------------------------------------------
    // A106 유형별 근거
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("지각 2회면 201 Proposal이고, 근거 문장·DRAFT 제안·REVIEWING 고충이 저장된다(도구 한도를 쓰지 않는다)")
    void attendanceEvidenceSavesDraft() throws Exception {
        long complaint = complaint(ME, "ATTENDANCE");
        attendance.setLate(ROOM, 2);
        long run = complaintRun(complaint, ME);

        MockHttpServletResponse response = propose(draft(run, complaint));

        assertThat(response.getStatus()).isEqualTo(201);
        Map<String, Object> body = JsonPath.read(text(response), "$");
        assertThat(body).containsOnlyKeys("id", "version", "contentHash", "status");
        assertThat(body).containsEntry("version", 1).containsEntry("status", "DRAFT");
        assertThat((String) body.get("contentHash")).matches("[0-9a-f]{64}");

        Map<String, Object> proposal = jdbc.queryForMap("select id, source, complaint_id, agent_run_id, room_id, "
                + "text, content_hash, status, options::text as options, evidence_snapshot::text as evidence "
                + "from rule_proposals");
        assertThat(String.valueOf(proposal.get("id"))).isEqualTo(body.get("id"));
        assertThat(proposal).containsEntry("source", "COMPLAINT").containsEntry("complaint_id", complaint)
                .containsEntry("agent_run_id", run).containsEntry("room_id", ROOM).containsEntry("text", TEXT)
                .containsEntry("content_hash", body.get("contentHash")).containsEntry("status", "DRAFT");
        assertThat((String) proposal.get("options")).contains("찬성", "반대");
        assertThat((String) proposal.get("evidence")).contains("최근 2주 회의 지각 2회").doesNotContain(RAW_MARKER);

        Map<String, Object> saved = savedComplaint(complaint);
        assertThat(saved).containsEntry("status", "REVIEWING").containsEntry("rule_proposal_id", proposal.get("id"));
        assertThat((String) saved.get("verification")).contains("최근 2주 회의 지각 2회").doesNotContain(RAW_MARKER);

        // 최근 14일을 묻는다
        assertThat(attendance.calls()).hasSize(1);
        assertThat(attendance.calls().getFirst().roomId()).isEqualTo(ROOM);
        assertThat(attendance.calls().getFirst().since())
                .isBetween(NOW.minus(Duration.ofDays(15)), NOW.minus(Duration.ofDays(13)));
        // A106은 16개 도구 밖이라 호출 기록과 한도를 쓰지 않는다. 팀에는 아직 아무것도 보이지 않는다
        assertThat(count("agent_steps")).isZero();
        assertThat(count("messages where visibility = 'TEAM'")).isZero();
    }

    @Test
    @DisplayName("지각이 1회면 409 INVALID_STATE이고 제안 없이 고충이 UNVERIFIED로 저장된다")
    void attendanceBelowThreshold() throws Exception {
        long complaint = complaint(ME, "ATTENDANCE");
        attendance.setLate(ROOM, 1);

        assertInsufficient(complaint);
    }

    @Test
    @DisplayName("DELAY는 마감이 지난 미완료 할 일 2건이면 저장한다")
    void delayEvidence() throws Exception {
        overdueTask(ROOM);
        overdueTask(ROOM);
        long complaint = complaint(ME, "DELAY");

        assertThat(propose(draft(complaintRun(complaint, ME), complaint)).getStatus()).isEqualTo(201);

        assertThat(evidence()).contains("마감이 지난 할 일 2건");
    }

    @Test
    @DisplayName("DELAY에서 완료·취소·비활성·마감 전·다른 방 할 일은 세지 않는다")
    void delayCountsOnlyOpenOverdueOfRoom() throws Exception {
        overdueTask(ROOM);
        jdbc.update("update tasks set status = 'DONE' where id = ?", overdueTask(ROOM));
        jdbc.update("update tasks set status = 'CANCELLED' where id = ?", overdueTask(ROOM));
        jdbc.update("update tasks set is_active = false where id = ?", overdueTask(ROOM));
        task(ROOM, 90);
        overdueTask(OTHER_ROOM);
        overdueTask(OTHER_ROOM);

        assertInsufficient(complaint(ME, "DELAY"));
    }

    @Test
    @DisplayName("NO_RESPONSE는 14일 전부터 어제까지 답 없는 팔로업 2건이면 저장한다")
    void noResponseEvidence() throws Exception {
        long taskId = task(ROOM, 90);
        followup(ROOM, MATE, TODAY.minusDays(14), taskId, false);
        followup(ROOM, MATE, TODAY.minusDays(1), taskId, false);
        long complaint = complaint(ME, "NO_RESPONSE");

        assertThat(propose(draft(complaintRun(complaint, ME), complaint)).getStatus()).isEqualTo(201);

        assertThat(evidence()).contains("최근 2주 답이 없는 질문 2건");
    }

    @Test
    @DisplayName("NO_RESPONSE에서 오늘·15일 전·답한 질문·다른 방의 질문은 세지 않는다")
    void noResponseWindow() throws Exception {
        long taskId = task(ROOM, 90);
        followup(ROOM, MATE, TODAY.minusDays(1), taskId, false);
        followup(ROOM, MATE, TODAY, taskId, false);
        followup(ROOM, MATE, TODAY.minusDays(15), taskId, false);
        followup(ROOM, MATE, TODAY.minusDays(2), taskId, true);
        long otherTask = task(OTHER_ROOM, 90);
        followup(OTHER_ROOM, MATE, TODAY.minusDays(3), otherTask, false);

        assertInsufficient(complaint(ME, "NO_RESPONSE"));
    }

    @Test
    @DisplayName("WORKLOAD는 최댓값이 팀 평균의 1.5배 이상이면 배수 문장을 근거로 저장한다")
    void workloadEvidence() throws Exception {
        assignedTask(ME, 300);
        assignedTask(MATE, 100);
        assignedTask(THIRD, 100);
        long complaint = complaint(ME, "WORKLOAD");

        assertThat(propose(draft(complaintRun(complaint, ME), complaint)).getStatus()).isEqualTo(201);

        assertThat(evidence()).containsPattern("업무량이 가장 많은 팀원이 팀 평균의 [0-9.]+배");
    }

    @Test
    @DisplayName("WORKLOAD에서 쏠림이 1.5배 미만이면 409 + UNVERIFIED")
    void workloadBalanced() throws Exception {
        assignedTask(ME, 120);
        assignedTask(MATE, 100);
        assignedTask(THIRD, 100);

        assertInsufficient(complaint(ME, "WORKLOAD"));
    }

    @Test
    @DisplayName("UNVERIFIABLE은 다른 기록이 있어도 확인 불가라 409 + UNVERIFIED")
    void unverifiableCategory() throws Exception {
        attendance.setLate(ROOM, 5);
        overdueTask(ROOM);
        overdueTask(ROOM);

        assertInsufficient(complaint(ME, "UNVERIFIABLE"));
    }

    @Test
    @DisplayName("근거 부족으로 UNVERIFIED가 된 고충은 근거가 생기면 다시 초안을 저장할 수 있다")
    void unverifiedCanBeProposedLater() throws Exception {
        long complaint = complaint(ME, "ATTENDANCE");
        long run = complaintRun(complaint, ME);
        attendance.setLate(ROOM, 1);
        assertThat(propose(draft(run, complaint)).getStatus()).isEqualTo(409);
        attendance.setLate(ROOM, 2);

        assertThat(propose(draft(run, complaint)).getStatus()).isEqualTo(201);

        assertThat(savedComplaint(complaint)).containsEntry("status", "REVIEWING");
    }

    @Test
    @DisplayName("출석을 읽지 못하면 503이고 아무것도 저장하지 않는다")
    void attendanceUnavailable() throws Exception {
        long complaint = complaint(ME, "ATTENDANCE");
        attendance.makeUnavailable();

        assertError(propose(draft(complaintRun(complaint, ME), complaint)), 503, "DEPENDENCY_UNAVAILABLE");

        assertNothingSaved(complaint);
    }

    // ---------------------------------------------------------------------------
    // A106 이름 금지, 선택지, 필드 조합
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("문구나 선택지에 팀원 이름이 있으면 400이고 저장하지 않는다")
    void memberNameRejected() throws Exception {
        long complaint = readyComplaint();
        long run = complaintRun(complaint, ME);
        Map<String, Object> inText = draft(run, complaint);
        inText.put("text", NAME + "은 회의에 늦지 않기");
        Map<String, Object> inOption = draft(run, complaint);
        inOption.put("options", List.of("찬성", NAME + "만 적용"));

        assertThat(propose(inText).getStatus()).isEqualTo(400);
        assertThat(propose(inOption).getStatus()).isEqualTo(400);

        assertNothingSaved(complaint);
    }

    @Test
    @DisplayName("팀원 이름 목록을 읽지 못하면 503이고 아무것도 저장하지 않는다")
    void memberNamesUnavailable() throws Exception {
        long complaint = readyComplaint();
        names.makeUnavailable();

        assertError(propose(draft(complaintRun(complaint, ME), complaint)), 503, "DEPENDENCY_UNAVAILABLE");

        assertNothingSaved(complaint);
    }

    @Test
    @DisplayName("선택지가 2개 미만이거나 3개 초과, 빈 문구, 필수 필드 누락, 미정의 필드, 멱등키 누락은 400")
    void invalidDraftRejected() throws Exception {
        long complaint = readyComplaint();
        long run = complaintRun(complaint, ME);
        List<Map<String, Object>> bodies = new ArrayList<>();
        bodies.add(with(draft(run, complaint), "options", List.of("찬성")));
        bodies.add(with(draft(run, complaint), "options", List.of("가", "나", "다", "라")));
        bodies.add(with(draft(run, complaint), "options", List.of("찬성", " ")));
        bodies.add(with(draft(run, complaint), "text", " "));
        bodies.add(with(draft(run, complaint), "source", "OTHER"));
        bodies.add(with(draft(run, complaint), "passed", true));
        Map<String, Object> noEvidenceIds = draft(run, complaint);
        noEvidenceIds.remove("evidenceIds");
        bodies.add(noEvidenceIds);
        // 문구와 선택지는 투표 제목·선택지(varchar 300)가 되므로 301자는 받지 않는다
        bodies.add(with(draft(run, complaint), "text", "가".repeat(301)));
        bodies.add(with(draft(run, complaint), "options", List.of("찬성", "가".repeat(301))));

        for (Map<String, Object> body : bodies) {
            assertError(propose(body), 400, "VALIDATION_ERROR");
        }
        assertError(perform(post(PROPOSALS).header("Authorization", "Bearer " + TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(draft(run, complaint)))), 400, "VALIDATION_ERROR");

        assertNothingSaved(complaint);
    }

    @Test
    @DisplayName("선택지 3개는 저장한다")
    void threeOptionsAllowed() throws Exception {
        long complaint = readyComplaint();

        assertThat(propose(with(draft(complaintRun(complaint, ME), complaint), "options",
                List.of("찬성", "반대", "보류"))).getStatus()).isEqualTo(201);
    }

    @Test
    @DisplayName("COMPLAINT에 complaintId가 없거나 DATA_PATTERN에 있으면 400 INVALID_FIELD_COMBINATION")
    void invalidCombination() throws Exception {
        long complaint = readyComplaint();
        Map<String, Object> missing = draft(complaintRun(complaint, ME), complaint);
        missing.remove("complaintId");
        Map<String, Object> extra = dataDraft(teamRun(ROOM));
        extra.put("complaintId", String.valueOf(complaint));

        assertError(propose(missing), 400, "INVALID_FIELD_COMBINATION");
        assertError(propose(extra), 400, "INVALID_FIELD_COMBINATION");

        assertNothingSaved(complaint);
    }

    // ---------------------------------------------------------------------------
    // A106 권한과 상태
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("신고자가 아닌 팀원의 비공개 실행과 팀 실행으로는 남의 고충을 초안으로 만들 수 없다(403)")
    void onlyReporterRun() throws Exception {
        long complaint = readyComplaint();
        long mates = runs.startPrivate(ROOM, TriggerType.COMPLAINT_BATCH, "mate-run", MATE);

        assertThat(propose(draft(mates, complaint)).getStatus()).isEqualTo(403);
        assertThat(propose(draft(teamRun(ROOM), complaint)).getStatus()).isEqualTo(403);

        assertNothingSaved(complaint);
    }

    @Test
    @DisplayName("COMPLAINT_BATCH·HOURLY가 아닌 실행은 403이고, HOURLY 비공개 실행은 저장한다")
    void triggerRestricted() throws Exception {
        long complaint = readyComplaint();
        for (TriggerType trigger : TriggerType.values()) {
            if (trigger == TriggerType.COMPLAINT_BATCH || trigger == TriggerType.HOURLY) {
                continue;
            }
            long run = runs.startPrivate(ROOM, trigger, "trigger-" + trigger, ME);
            assertThat(propose(draft(run, complaint)).getStatus()).as("%s", trigger).isEqualTo(403);
        }
        assertNothingSaved(complaint);

        long hourly = runs.startPrivate(ROOM, TriggerType.HOURLY, "hourly-me", ME);
        assertThat(propose(draft(hourly, complaint)).getStatus()).isEqualTo(201);
    }

    @Test
    @DisplayName("없는 실행·다른 방 실행은 403, 서비스 토큰이 없으면 401")
    void capabilityRequired() throws Exception {
        long complaint = readyComplaint();
        long otherRoomRun = runs.startPrivate(OTHER_ROOM, TriggerType.COMPLAINT_BATCH, "other", ME);

        assertError(propose(draft(999_999L, complaint)), 403, "INVALID_RUN_CAPABILITY");
        assertError(propose(draft(otherRoomRun, complaint)), 403, "INVALID_RUN_CAPABILITY");
        assertError(perform(post(PROPOSALS).header("Idempotency-Key", "k")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(draft(complaintRun(complaint, ME), complaint)))),
                401, "UNAUTHENTICATED");

        assertNothingSaved(complaint);
    }

    @Test
    @DisplayName("없는 고충과 다른 방의 고충은 404")
    void complaintOfOtherRoomNotFound() throws Exception {
        attendance.setLate(ROOM, 2);
        attendance.setLate(OTHER_ROOM, 2);
        long otherRoomComplaint = complaint(OTHER_ROOM, ME, "ATTENDANCE");
        long run = runs.startPrivate(ROOM, TriggerType.COMPLAINT_BATCH, "mine", ME);

        assertError(propose(draft(run, otherRoomComplaint)), 404, "RESOURCE_NOT_FOUND");
        assertError(propose(draft(run, 999_999L)), 404, "RESOURCE_NOT_FOUND");

        assertThat(count("rule_proposals")).isZero();
    }

    @Test
    @DisplayName("분류 전이거나 상담 안내로 종결한 고충은 409 INVALID_STATE")
    void unclassifiedOrResolved() throws Exception {
        attendance.setLate(ROOM, 2);
        long unclassified = complaint(ME, null);
        long resolved = complaint(ME, "UNVERIFIABLE");
        jdbc.update("update complaints set status = 'RESOLVED' where id = ?", resolved);

        for (long complaint : new long[] {unclassified, resolved}) {
            assertError(propose(draft(complaintRun(complaint, ME), complaint)), 409, "INVALID_STATE");
        }

        assertThat(count("rule_proposals")).isZero();
        assertThat(savedComplaint(unclassified)).containsEntry("status", "RECEIVED");
        assertThat(savedComplaint(resolved)).containsEntry("status", "RESOLVED");
    }

    // ---------------------------------------------------------------------------
    // A106 재작성, 중복, 데이터 패턴
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("REVIEW_FAILED 제안이 있으면 같은 제안을 version 2 DRAFT로 다시 쓴다")
    void rewriteAfterReviewFailure() throws Exception {
        long complaint = readyComplaint();
        long run = complaintRun(complaint, ME);
        MockHttpServletResponse first = propose(draft(run, complaint));
        assertThat(first.getStatus()).isEqualTo(201);
        jdbc.update("update rule_proposals set status = 'REVIEW_FAILED'");

        MockHttpServletResponse second = propose(with(draft(run, complaint), "text", "지각하면 미리 알리기"));

        assertThat(second.getStatus()).isEqualTo(201);
        assertThat(JsonPath.<String>read(text(second), "$.id")).isEqualTo(JsonPath.<String>read(text(first), "$.id"));
        assertThat(JsonPath.<Integer>read(text(second), "$.version")).isEqualTo(2);
        assertThat(JsonPath.<String>read(text(second), "$.status")).isEqualTo("DRAFT");
        assertThat(JsonPath.<String>read(text(second), "$.contentHash"))
                .isNotEqualTo(JsonPath.<String>read(text(first), "$.contentHash"));
        assertThat(count("rule_proposals")).isOne();
        assertThat(savedComplaint(complaint)).containsEntry("status", "REVIEWING");
    }

    @Test
    @DisplayName("재작성 때 근거가 사라지면 409이고 REVIEWING 고충도 UNVERIFIED가 되며 제안은 그대로다")
    void rewriteWithoutEvidence() throws Exception {
        long complaint = readyComplaint();
        long run = complaintRun(complaint, ME);
        assertThat(propose(draft(run, complaint)).getStatus()).isEqualTo(201);
        jdbc.update("update rule_proposals set status = 'REVIEW_FAILED'");
        attendance.setLate(ROOM, 0);

        assertError(propose(draft(run, complaint)), 409, "INVALID_STATE");

        assertThat(savedComplaint(complaint)).containsEntry("status", "UNVERIFIED");
        assertThat(count("rule_proposals where version = 1 and status = 'REVIEW_FAILED'")).isOne();
    }

    // 초안 저장은 됐는데 검토(A107)가 일시 장애로 실패하면 모델이 review_proposal을 다시 부른다.
    // 그때 A106이 거절하면 고충이 REVIEWING에 멈추므로, 쓴 실행은 검토 전 초안을 다시 쓸 수 있어야 한다
    @Test
    @DisplayName("검토 전(DRAFT) 초안은 쓴 실행이 다시 쓰면 201이고 version이 오른다")
    void sameRunRewritesDraft() throws Exception {
        long complaint = readyComplaint();
        long run = complaintRun(complaint, ME);
        MockHttpServletResponse first = propose(draft(run, complaint));
        assertThat(first.getStatus()).isEqualTo(201);

        MockHttpServletResponse second = propose(with(draft(run, complaint), "text", "지각하면 미리 알리기"));

        assertThat(second.getStatus()).isEqualTo(201);
        assertThat(JsonPath.<String>read(text(second), "$.id")).isEqualTo(JsonPath.<String>read(text(first), "$.id"));
        assertThat(JsonPath.<Integer>read(text(second), "$.version")).isEqualTo(2);
        assertThat(JsonPath.<String>read(text(second), "$.status")).isEqualTo("DRAFT");
        assertThat(JsonPath.<String>read(text(second), "$.contentHash"))
                .isNotEqualTo(JsonPath.<String>read(text(first), "$.contentHash"));
        assertThat(count("rule_proposals")).isOne();
        assertThat(savedComplaint(complaint)).containsEntry("status", "REVIEWING");
    }

    // 다른 실행이 검토 중일 수 있는 초안을 바꾸지 못하게 한다
    @Test
    @DisplayName("다른 실행의 검토 전(DRAFT) 초안은 409이고 내용이 바뀌지 않는다")
    void otherRunCannotRewriteDraft() throws Exception {
        long complaint = readyComplaint();
        assertThat(propose(draft(complaintRun(complaint, ME), complaint)).getStatus()).isEqualTo(201);
        long other = runs.startPrivate(ROOM, TriggerType.HOURLY, "other-run-of-reporter", ME);

        assertError(propose(with(draft(other, complaint), "text", "다른 문구")), 409, "INVALID_STATE");

        assertThat(count("rule_proposals where version = 1 and text = '" + TEXT + "'")).isOne();
    }

    // 검토가 실패한 채 실행이 끝나면 배치가 새 실행을 만든다(이슈 #73). 새 실행이 다시 쓰지 못하면 계속 멈춘다
    @ParameterizedTest
    @EnumSource(value = RunOutcome.class, names = {"COMPLETED", "ERROR", "TOOL_BUDGET_EXCEEDED"})
    @DisplayName("끝난 실행(성공·실패·한도 초과)의 DRAFT는 새 실행이 고쳐 쓰고 version 2가 된다")
    void 끝난_실행의_DRAFT는_새_실행이_고쳐_쓴다(RunOutcome outcome) throws Exception {
        long complaint = readyComplaint();
        long run = complaintRun(complaint, ME);
        MockHttpServletResponse first = propose(draft(run, complaint));
        assertThat(first.getStatus()).isEqualTo(201);
        long retry = runs.startPrivate(ROOM, TriggerType.COMPLAINT_BATCH, "complaint-" + complaint + "-retry-1", ME);
        // 처음 실행이 아직 도는 동안에는 여전히 409
        runs.claim(run).orElseThrow();
        assertError(propose(with(draft(retry, complaint), "text", "지각하면 미리 알리기")), 409, "INVALID_STATE");
        runs.finish(run, outcome);

        MockHttpServletResponse second = propose(with(draft(retry, complaint), "text", "지각하면 미리 알리기"));

        assertThat(second.getStatus()).isEqualTo(201);
        assertThat(JsonPath.<String>read(text(second), "$.id")).isEqualTo(JsonPath.<String>read(text(first), "$.id"));
        assertThat(JsonPath.<Integer>read(text(second), "$.version")).isEqualTo(2);
        assertThat(JsonPath.<String>read(text(second), "$.status")).isEqualTo("DRAFT");
        assertThat(count("rule_proposals where agent_run_id = " + retry + " and version = 2")).isOne();
        assertThat(savedComplaint(complaint)).containsEntry("status", "REVIEWING");
    }

    // 다시 쓰기가 제안 행을 잠그지 않으면, 방금 통과한 제안을 옛 상태(DRAFT)로 알고 덮어쓴다
    @Test
    @DisplayName("DATA_PATTERN 다시 쓰기는 진행 중인 검토 결과 저장을 기다린 뒤 통과한 제안을 409로 거절한다")
    void dataPatternRewriteWaitsForReviewSave() throws Exception {
        overdueTask(ROOM);
        overdueTask(ROOM);
        long run = teamRun(ROOM);
        assertThat(propose(dataDraft(run)).getStatus()).isEqualTo(201);

        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<Integer> rewrite = transaction.execute(status -> {
                // 검토 결과 저장이 제안 행을 바꾸고 아직 커밋하지 않은 상황
                jdbc.update("update rule_proposals set status = 'REVIEW_PASSED'");
                Future<Integer> pending = pool.submit(() -> propose(dataDraft(run)).getStatus());
                assertThatThrownBy(() -> pending.get(1, TimeUnit.SECONDS)).isInstanceOf(TimeoutException.class);
                return pending;
            });
            assertThat(rewrite.get(10, TimeUnit.SECONDS)).isEqualTo(409);
        }
        assertThat(count("rule_proposals where version = 1 and status = 'REVIEW_PASSED'")).isOne();
    }

    @Test
    @DisplayName("검토를 통과했거나 끝난 제안은 쓴 실행이어도 409이고 내용이 바뀌지 않는다")
    void existingProposalConflicts() throws Exception {
        long complaint = readyComplaint();
        long run = complaintRun(complaint, ME);
        assertThat(propose(draft(run, complaint)).getStatus()).isEqualTo(201);

        for (String status : new String[] {"REVIEW_PASSED", "AWAITING_APPROVAL", "APPROVED", "PUBLISHED",
                "REJECTED", "EXPIRED", "HELD"}) {
            jdbc.update("update rule_proposals set status = ?", status);
            assertThat(propose(with(draft(run, complaint), "text", "다른 문구")).getStatus()).as(status).isEqualTo(409);
        }

        assertThat(count("rule_proposals")).isOne();
        assertThat(count("rule_proposals where version = 1 and text = '" + TEXT + "'")).isOne();
    }

    @Test
    @DisplayName("DATA_PATTERN은 팀 실행에서 할 일 지연 2건으로 complaintId 없이 저장한다")
    void dataPatternDraft() throws Exception {
        overdueTask(ROOM);
        overdueTask(ROOM);

        assertThat(propose(dataDraft(teamRun(ROOM))).getStatus()).isEqualTo(201);

        assertThat(count("rule_proposals where source = 'DATA_PATTERN' and complaint_id is null")).isOne();
        assertThat(evidence()).contains("마감이 지난 할 일 2건");
    }

    @Test
    @DisplayName("DATA_PATTERN은 유형이 DELAY 고정이라 다른 기록만 있으면 409, 비공개 실행은 403")
    void dataPatternRestrictions() throws Exception {
        attendance.setLate(ROOM, 5);
        overdueTask(ROOM);
        assertError(propose(dataDraft(teamRun(ROOM))), 409, "INVALID_STATE");

        overdueTask(ROOM);
        long privateRun = runs.startPrivate(ROOM, TriggerType.HOURLY, "private-hourly", ME);
        assertThat(propose(dataDraft(privateRun)).getStatus()).isEqualTo(403);

        assertThat(count("rule_proposals")).isZero();
    }

    @Test
    @DisplayName("DATA_PATTERN은 같은 실행이면 DRAFT·REVIEW_FAILED를 다시 쓰고, 통과한 뒤에는 409")
    void dataPatternPerRun() throws Exception {
        overdueTask(ROOM);
        overdueTask(ROOM);
        long run = teamRun(ROOM);
        assertThat(propose(dataDraft(run)).getStatus()).isEqualTo(201);

        MockHttpServletResponse again = propose(dataDraft(run));
        assertThat(again.getStatus()).isEqualTo(201);
        assertThat(JsonPath.<Integer>read(text(again), "$.version")).isEqualTo(2);
        jdbc.update("update rule_proposals set status = 'REVIEW_FAILED'");
        MockHttpServletResponse rewritten = propose(dataDraft(run));

        assertThat(rewritten.getStatus()).isEqualTo(201);
        assertThat(JsonPath.<Integer>read(text(rewritten), "$.version")).isEqualTo(3);
        jdbc.update("update rule_proposals set status = 'REVIEW_PASSED'");
        assertError(propose(dataDraft(run)), 409, "INVALID_STATE");
        assertThat(count("rule_proposals")).isOne();
    }

    // 같은 제안이 매시간 반복해서 올라오는 것을 막는다(HOURLY 실행은 시간마다 새로 생긴다)
    @Test
    @DisplayName("DATA_PATTERN은 방에 진행 중인 데이터 패턴 제안이 있으면 다른 실행에서 409")
    void dataPatternBlockedWhileOpen() throws Exception {
        overdueTask(ROOM);
        overdueTask(ROOM);
        assertThat(propose(dataDraft(teamRun(ROOM))).getStatus()).isEqualTo(201);

        for (String status : new String[] {"DRAFT", "REVIEW_FAILED", "REVIEW_PASSED", "AWAITING_APPROVAL",
                "APPROVED"}) {
            jdbc.update("update rule_proposals set status = ?", status);
            assertError(propose(dataDraft(teamRun(ROOM))), 409, "INVALID_STATE");
        }

        assertThat(count("rule_proposals")).isOne();
    }

    // 검토를 끝내지 못하고 멈춘 초안이 방을 계속 막지 않는다. 시각은 방 시계 기준이다(데모 시간 이동)
    @ParameterizedTest
    @ValueSource(strings = {"DRAFT", "REVIEW_FAILED"})
    @DisplayName("DATA_PATTERN은 검토 전·검토 실패 초안이 만든 지 1시간이 지나면 막지 않는다")
    void staleUnfinishedDataPatternDoesNotBlock(String status) throws Exception {
        assertDataPatternBlocksFor(status, Duration.ofHours(1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"REVIEW_PASSED", "AWAITING_APPROVAL", "APPROVED"})
    @DisplayName("DATA_PATTERN은 검토를 통과해 게시를 기다리는 초안이 14일이 지나면 막지 않는다")
    void staleWaitingDataPatternDoesNotBlock(String status) throws Exception {
        assertDataPatternBlocksFor(status, Duration.ofDays(14));
    }

    private void assertDataPatternBlocksFor(String status, Duration lifetime) throws Exception {
        overdueTask(ROOM);
        overdueTask(ROOM);
        assertThat(propose(dataDraft(teamRun(ROOM))).getStatus()).isEqualTo(201);
        jdbc.update("update rule_proposals set status = ?", status);

        clock.setRoomNow(ROOM, NOW.plus(lifetime).minusSeconds(1));
        assertError(propose(dataDraft(teamRun(ROOM))), 409, "INVALID_STATE");

        clock.setRoomNow(ROOM, NOW.plus(lifetime));
        assertThat(propose(dataDraft(teamRun(ROOM))).getStatus()).isEqualTo(201);
    }

    @Test
    @DisplayName("DATA_PATTERN은 14일 안에 PUBLISHED·HELD가 된 것이 있으면 409, 14일이 지나면 저장한다")
    void dataPatternBlockedAfterClose() throws Exception {
        overdueTask(ROOM);
        overdueTask(ROOM);
        assertThat(propose(dataDraft(teamRun(ROOM))).getStatus()).isEqualTo(201);

        for (String status : new String[] {"PUBLISHED", "HELD"}) {
            jdbc.update("update rule_proposals set status = ?, closed_at = ?", status,
                    Timestamp.from(NOW.minus(Duration.ofDays(13))));
            assertError(propose(dataDraft(teamRun(ROOM))), 409, "INVALID_STATE");
        }
        jdbc.update("update rule_proposals set closed_at = ?", Timestamp.from(NOW.minus(Duration.ofDays(15))));

        assertThat(propose(dataDraft(teamRun(ROOM))).getStatus()).isEqualTo(201);
    }

    @Test
    @DisplayName("거절·만료된 데이터 패턴 제안과 다른 방의 제안은 새 초안을 막지 않는다")
    void dataPatternNotBlockedByRejected() throws Exception {
        overdueTask(ROOM);
        overdueTask(ROOM);
        overdueTask(OTHER_ROOM);
        overdueTask(OTHER_ROOM);
        assertThat(propose(dataDraft(teamRun(ROOM))).getStatus()).isEqualTo(201);
        Map<String, Object> other = with(dataDraft(teamRun(OTHER_ROOM)), "roomId", String.valueOf(OTHER_ROOM));
        assertThat(propose(other).getStatus()).isEqualTo(201);

        for (String status : new String[] {"REJECTED", "EXPIRED"}) {
            jdbc.update("update rule_proposals set status = ? where room_id = ?", status, ROOM);
            assertThat(propose(dataDraft(teamRun(ROOM))).getStatus()).as(status).isEqualTo(201);
        }
    }

    @Test
    @DisplayName("서로 다른 실행의 DATA_PATTERN 요청이 동시에 와도 하나만 저장한다")
    void dataPatternConcurrent() throws Exception {
        overdueTask(ROOM);
        overdueTask(ROOM);
        List<Map<String, Object>> bodies = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            bodies.add(dataDraft(teamRun(ROOM)));
        }
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(bodies.size())) {
            List<Future<Integer>> results = bodies.stream().map(body -> pool.submit(() -> {
                start.await();
                return propose(body).getStatus();
            })).toList();
            start.countDown();

            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> result : results) {
                statuses.add(result.get());
            }
            assertThat(statuses).containsExactlyInAnyOrder(201, 409, 409, 409, 409, 409);
        }
        assertThat(count("rule_proposals")).isOne();
    }

    // ---------------------------------------------------------------------------
    // A105 send_private_message
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("A105는 실행 주인에게 PRIVATE_REPLY를 저장하고 200 Message, 주인에게만 알리며 쓰기 step을 남긴다")
    void privateReplyToRunOwner() throws Exception {
        long complaint = complaint(ME, "ATTENDANCE");
        long run = complaintRun(complaint, ME);

        MockHttpServletResponse response = reply(replyBody(run));

        assertThat(response.getStatus()).isEqualTo(200);
        Map<String, Object> body = JsonPath.read(text(response), "$");
        assertThat(body).containsOnlyKeys("id", "roomId", "sequence", "senderKind", "senderMemberId", "kind",
                "body", "createdAt", "voteId", "assignmentOfferId", "approvalId", "traceAvailable");
        assertThat(body).containsEntry("senderKind", "AGENT").containsEntry("senderMemberId", null)
                .containsEntry("kind", "PRIVATE_REPLY").containsEntry("body", REPLY)
                .containsEntry("traceAvailable", false);
        Map<String, Object> saved = jdbc.queryForMap("select * from messages where id = ?",
                Long.parseLong((String) body.get("id")));
        assertThat(saved).containsEntry("visibility", "PRIVATE").containsEntry("private_member_id", ME)
                .containsEntry("agent_run_id", run);
        assertThat(push.memberCalls()).containsExactly(new FakePushPort.MemberCall(ROOM, ME));
        assertThat(push.teamCalls()).isEmpty();
        assertThat(count("agent_steps where tool_name = 'send_private_message' and is_write and result_code = 'OK'"))
                .isOne();
    }

    @Test
    @DisplayName("A105를 받은 RECEIVED 고충은 UNVERIFIED가 되고 nextCheckAt은 하루 뒤의 배치 시각이다")
    void privateReplyMarksUnverified() throws Exception {
        long complaint = complaint(ME, "ATTENDANCE");

        assertThat(reply(replyBody(complaintRun(complaint, ME))).getStatus()).isEqualTo(200);

        assertThat(savedComplaint(complaint)).containsEntry("status", "UNVERIFIED");
        assertThat(nextCheckAt(complaint)).isEqualTo(TOMORROW_BATCH);
    }

    @Test
    @DisplayName("배치 시각 정각(21:00)에 답해도 nextCheckAt은 다음 날 21:00이고, 방 설정의 배치 시각을 따른다")
    void nextCheckUsesRoomBatchTime() throws Exception {
        long first = complaint(ME, "ATTENDANCE");
        clock.setRoomNow(ROOM, Instant.parse("2026-12-14T12:00:00Z"));
        assertThat(reply(replyBody(complaintRun(first, ME))).getStatus()).isEqualTo(200);
        assertThat(nextCheckAt(first)).isEqualTo(TOMORROW_BATCH);

        long second = complaint(MATE, "ATTENDANCE");
        clock.setRoomNow(ROOM, NOW);
        settings.setComplaintBatchTime(ROOM, LocalTime.of(18, 30));
        assertThat(reply(replyBody(complaintRun(second, MATE))).getStatus()).isEqualTo(200);
        // 서울 2026-12-15 18:30
        assertThat(nextCheckAt(second)).isEqualTo(Instant.parse("2026-12-15T09:30:00Z"));
    }

    // 재시도 실행의 키에는 -retry-N이 붙는다(이슈 #73). 키를 못 읽으면 고충 상태가 갱신되지 않는다
    @Test
    @DisplayName("재시도 키(complaint-{id}-retry-N)의 실행에서 A105를 보내도 그 고충을 찾아 UNVERIFIED로 바꾼다")
    void 재시도_키의_실행도_A105가_고충을_찾는다() throws Exception {
        long complaint = complaint(ME, "ATTENDANCE");
        long retry = runs.startPrivate(ROOM, TriggerType.COMPLAINT_BATCH, "complaint-" + complaint
                + "-retry-" + NOW.getEpochSecond(), ME);

        assertThat(reply(replyBody(retry)).getStatus()).isEqualTo(200);

        assertThat(savedComplaint(complaint)).containsEntry("status", "UNVERIFIED");
    }

    // 분류 전에 UNVERIFIED가 되면 분류 배치(RECEIVED만 읽는다)에서 빠져 영영 분류되지 않는다
    @Test
    @DisplayName("분류 전 고충의 실행에서 A105를 보내면 답장은 가고 상태는 RECEIVED 그대로다")
    void privateReplyKeepsUnclassified() throws Exception {
        long complaint = complaint(ME, null);

        assertThat(reply(replyBody(complaintRun(complaint, ME))).getStatus()).isEqualTo(200);

        assertThat(savedComplaint(complaint)).containsEntry("status", "RECEIVED");
        assertThat(count("messages where sender_kind = 'AGENT'")).isOne();
    }

    @Test
    @DisplayName("초안을 저장해 REVIEWING인 고충은 A105를 보내도 상태가 그대로다")
    void privateReplyKeepsReviewing() throws Exception {
        long complaint = readyComplaint();
        long run = complaintRun(complaint, ME);
        assertThat(propose(draft(run, complaint)).getStatus()).isEqualTo(201);

        assertThat(reply(replyBody(run)).getStatus()).isEqualTo(200);

        assertThat(savedComplaint(complaint)).containsEntry("status", "REVIEWING");
    }

    @Test
    @DisplayName("팀 실행·없는 실행·다른 방 실행의 A105는 403이고 메시지와 상태 변화가 없다")
    void privateReplyOnlyFromPrivateRun() throws Exception {
        long complaint = complaint(ME, "ATTENDANCE");
        long teamRun = runs.start(ROOM, TriggerType.COMPLAINT_BATCH, "complaint-" + complaint);
        long otherRoomRun = runs.startPrivate(OTHER_ROOM, TriggerType.COMPLAINT_BATCH, "other", ME);

        assertThat(reply(replyBody(teamRun)).getStatus()).isEqualTo(403);
        assertError(reply(replyBody(999_999L)), 403, "INVALID_RUN_CAPABILITY");
        assertError(reply(replyBody(otherRoomRun)), 403, "INVALID_RUN_CAPABILITY");

        assertThat(count("messages where sender_kind = 'AGENT'")).isZero();
        assertThat(savedComplaint(complaint)).containsEntry("status", "RECEIVED");
        assertThat(push.memberCalls()).isEmpty();
    }

    @Test
    @DisplayName("A105는 수신자 지정 등 미정의 필드, 빈 text, 멱등키 누락을 400으로 거절한다")
    void privateReplyRejectsRecipient() throws Exception {
        long complaint = complaint(ME, "ATTENDANCE");
        long run = complaintRun(complaint, ME);

        assertError(reply(with(replyBody(run), "memberId", String.valueOf(MATE))), 400, "VALIDATION_ERROR");
        assertError(reply(with(replyBody(run), "text", " ")), 400, "VALIDATION_ERROR");
        assertError(perform(post(PRIVATE_REPLY).header("Authorization", "Bearer " + TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(replyBody(run)))), 400, "VALIDATION_ERROR");

        assertThat(count("messages where sender_kind = 'AGENT'")).isZero();
    }

    @Test
    @DisplayName("A105는 쓰기 한도를 차감해 4번째는 429이고 메시지가 늘지 않는다")
    void privateReplyConsumesWriteBudget() throws Exception {
        long run = complaintRun(complaint(ME, "ATTENDANCE"), ME);
        for (int i = 0; i < 3; i++) {
            assertThat(reply(replyBody(run)).getStatus()).isEqualTo(200);
        }

        assertError(reply(replyBody(run)), 429, "TOOL_BUDGET_EXCEEDED");

        assertThat(count("messages where sender_kind = 'AGENT'")).isEqualTo(3);
    }

    @Test
    @DisplayName("A105의 reasonSummary는 받되 고충 처리 실행의 판단 기록에는 남기지 않는다")
    void privateReplyReasonNotStored() throws Exception {
        long run = complaintRun(complaint(ME, "ATTENDANCE"), ME);

        assertThat(reply(with(replyBody(run), "reasonSummary", RAW)).getStatus()).isEqualTo(200);

        assertThat(count("agent_steps where reason_summary like '%" + RAW_MARKER + "%'")).isZero();
    }

    // ---------------------------------------------------------------------------
    // 임시 어댑터(A 구현 전)
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("임시 AttendancePort는 503이다")
    void temporaryAdapters() {
        List<AttendancePort> realAttendance = context.getBeansOfType(AttendancePort.class).values().stream()
                .filter(bean -> !(bean instanceof FakeAttendancePort)).toList();

        assertThat(realAttendance).hasSize(1);
        assertThatThrownBy(() -> realAttendance.getFirst().countLate(ROOM, NOW))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE));
    }

    // ---------------------------------------------------------------------------
    // 준비·도우미
    // ---------------------------------------------------------------------------

    private long complaint(long reporter, String category) {
        return complaint(ROOM, reporter, category);
    }

    // 원문 PRIVATE 메시지와 분류까지 끝난(category가 null이면 분류 전) RECEIVED 고충
    private long complaint(long roomId, long reporter, String category) {
        long messageId = jdbc.queryForObject("insert into messages (room_id, sequence, visibility, "
                + "private_member_id, sender_member_id, sender_kind, kind, body, created_at, updated_at) "
                + "values (?, (select coalesce(max(sequence), 0) + 1 from messages where room_id = ?), 'PRIVATE', ?, "
                + "?, 'MEMBER', 'CHAT', ?, now(), now()) returning id",
                Long.class, roomId, roomId, reporter, reporter, RAW);
        return jdbc.queryForObject("insert into complaints (room_id, reporter_member_id, source_message_id, "
                + "category, summary, status, created_at, updated_at) values (?, ?, ?, ?, ?, 'RECEIVED', now(), now()) "
                + "returning id", Long.class, roomId, reporter, messageId, category,
                category == null ? null : "시험용 요약");
    }

    // 근거(지각 2회)까지 갖춘 고충
    private long readyComplaint() {
        attendance.setLate(ROOM, 2);
        return complaint(ME, "ATTENDANCE");
    }

    private long complaintRun(long complaintId, long reporter) {
        return runs.startPrivate(ROOM, TriggerType.COMPLAINT_BATCH, "complaint-" + complaintId, reporter);
    }

    private long teamRun(long roomId) {
        return runs.start(roomId, TriggerType.HOURLY, UUID.randomUUID().toString());
    }

    private long task(long roomId, int estimatedMinutes) {
        return creation.createManual(roomId, ME, new NewTaskCommand("시험 할 일", null,
                NOW.plus(Duration.ofDays(1)), null, List.of(), estimatedMinutes, List.of("초안"), List.of(), null));
    }

    private long overdueTask(long roomId) {
        long id = task(roomId, 90);
        jdbc.update("update tasks set due_at = ? where id = ?", Timestamp.from(NOW.minusSeconds(3600)), id);
        return id;
    }

    private void assignedTask(long memberId, int estimatedMinutes) {
        long taskId = task(ROOM, estimatedMinutes);
        assignments.proposeDirect(ROOM, taskId, memberId, "시험 준비", false);
        long offerId = jdbc.queryForObject("select id from task_assignments where task_id = ?", Long.class, taskId);
        assignments.respond(ROOM, taskId, offerId, memberId, true, null);
    }

    private void followup(long roomId, long memberId, LocalDate date, long taskId, boolean answered) {
        long question = jdbc.queryForObject("insert into messages (room_id, sequence, visibility, sender_kind, kind, "
                + "body, created_at, updated_at) values (?, (select coalesce(max(sequence), 0) + 1 from messages "
                + "where room_id = ?), 'TEAM', 'AGENT', 'FOLLOWUP', '시험 질문', now(), now()) returning id",
                Long.class, roomId, roomId);
        jdbc.update("insert into followups (room_id, member_id, local_date, task_id, question_message_id, "
                + "reply_message_id, responded_at, created_at, updated_at) "
                + "values (?, ?, ?, ?, ?, ?, ?, now(), now())",
                roomId, memberId, java.sql.Date.valueOf(date), taskId, question, answered ? question : null,
                answered ? Timestamp.from(NOW) : null);
    }

    private Map<String, Object> draft(long runId, long complaintId) {
        Map<String, Object> body = dataDraft(runId);
        body.put("source", "COMPLAINT");
        body.put("complaintId", String.valueOf(complaintId));
        return body;
    }

    private Map<String, Object> dataDraft(long runId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("roomId", String.valueOf(ROOM));
        body.put("runId", String.valueOf(runId));
        body.put("source", "DATA_PATTERN");
        body.put("text", TEXT);
        body.put("options", OPTIONS);
        body.put("evidenceIds", List.of());
        return body;
    }

    private Map<String, Object> replyBody(long runId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("roomId", String.valueOf(ROOM));
        body.put("runId", String.valueOf(runId));
        body.put("text", REPLY);
        return body;
    }

    private static Map<String, Object> with(Map<String, Object> body, String key, Object value) {
        body.put(key, value);
        return body;
    }

    private MockHttpServletResponse propose(Map<String, Object> body) throws Exception {
        return call(PROPOSALS, body);
    }

    private MockHttpServletResponse reply(Map<String, Object> body) throws Exception {
        return call(PRIVATE_REPLY, body);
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

    // 근거 부족의 공통 확인: 409, 제안 0건, 고충 UNVERIFIED(롤백되지 않는다)
    private void assertInsufficient(long complaint) throws Exception {
        assertError(propose(draft(complaintRun(complaint, ME), complaint)), 409, "INVALID_STATE");
        assertThat(count("rule_proposals")).isZero();
        assertThat(savedComplaint(complaint)).containsEntry("status", "UNVERIFIED");
    }

    private void assertNothingSaved(long complaint) {
        assertThat(count("rule_proposals")).isZero();
        assertThat(savedComplaint(complaint)).containsEntry("status", "RECEIVED")
                .containsEntry("rule_proposal_id", null);
    }

    private Map<String, Object> savedComplaint(long id) {
        return jdbc.queryForMap("select status, rule_proposal_id, verification_snapshot::text as verification "
                + "from complaints where id = ?", id);
    }

    private Instant nextCheckAt(long complaintId) {
        Timestamp value = jdbc.queryForObject("select next_check_at from complaints where id = ?", Timestamp.class,
                complaintId);
        return value == null ? null : value.toInstant();
    }

    private String evidence() {
        return jdbc.queryForObject("select evidence_snapshot::text from rule_proposals", String.class);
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
