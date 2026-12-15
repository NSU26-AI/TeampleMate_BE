/*
 * 담당 제안·응답·순위의 수용 기준을 고정하는 통합 테스트(이슈 #26 작업 4).
 * 대상: A063(제안 이력), A064(수락·거절), TaskAssignmentService.rank / proposeByAgent,
 *       A057의 직접 지정과 회의록 확정의 자원자 제안.
 * 기준: PRD F-10, 설계 2026-12-14-task-assignment-design.md 5·6절, openapi AssignmentOffer·OfferResponse.
 *
 * HTTP는 MockMvc, DB는 Testcontainers의 PostgreSQL을 쓰고 A 도메인 포트는 Fake로 바꿔 끼운다.
 * 순위(A094)와 에이전트 제안(A101)은 내부 도구 API가 아직 없어서 서비스 빈을 직접 부른다.
 *
 * 준비한 후보(업무의 요구 스킬은 ppt, 점수 = 일치 스킬 * 5 + 가용 시간 - 업무량):
 *   MATE  ppt, 600분 = 15점 (1위)
 *   THIRD ppt, 300분 = 10점 (2위)
 *   ME    없음, 300분 = 5점  (3위)
 */
package com.teamplemate.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.conversation.port.FakeMilestonePort;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.task.port.AssigneeCandidatePort.AssigneeProfile;
import com.teamplemate.task.port.FakeAssigneeCandidatePort;
import com.teamplemate.task.service.AssignmentScorePolicy.Ranked;
import com.teamplemate.task.service.TaskAssignmentService;
import com.teamplemate.task.service.TaskCreationService;
import com.teamplemate.task.service.TaskCreationService.MinutesCandidate;
import java.sql.Connection;
import java.sql.Statement;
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
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class TaskAssignmentApiTest {

    private static final long ROOM = 1L;
    private static final long OTHER_ROOM = 2L;
    private static final long ME = 10L;
    private static final long MATE = 11L;
    private static final long THIRD = 12L;
    /** 후보 목록에 없는 사람(방을 나간 사람). */
    private static final long LEFT = 99L;
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");
    private static final Instant DUE = Instant.parse("2026-12-20T09:00:00Z");

    private final JsonMapper json = new JsonMapper();
    private final MockMvc mvc;
    private final JdbcTemplate jdbc;
    private final DataSource dataSource;
    private final TaskCreationService creation;
    private final TaskAssignmentService assignments;
    private final FakeCurrentMemberPort currentMember;
    private final FakeRoomClockPort clock;
    private final FakeAssigneeCandidatePort candidates;
    private final FakeMilestonePort milestones;

    @Autowired
    TaskAssignmentApiTest(WebApplicationContext context, JdbcTemplate jdbc, DataSource dataSource,
            TaskCreationService creation, TaskAssignmentService assignments, FakeCurrentMemberPort currentMember,
            FakeRoomClockPort clock, FakeAssigneeCandidatePort candidates, FakeMilestonePort milestones) {
        this.mvc = MockMvcBuilders.webAppContextSetup(context).build();
        this.jdbc = jdbc;
        this.dataSource = dataSource;
        this.creation = creation;
        this.assignments = assignments;
        this.currentMember = currentMember;
        this.clock = clock;
        this.candidates = candidates;
        this.milestones = milestones;
    }

    @BeforeEach
    void reset() {
        jdbc.execute("truncate table task_rubric_links, task_events, task_steps, task_assignments, tasks "
                + "restart identity cascade");
        currentMember.clear();
        clock.clear();
        candidates.clear();
        milestones.clear();
        currentMember.signIn(ROOM, ME, false);
        clock.setRoomNow(ROOM, NOW);
        clock.setRoomZone(ROOM, ZoneId.of("Asia/Seoul"));
        candidates.setProfiles(ROOM, List.of(
                new AssigneeProfile(ME, Set.of(), 300, false),
                new AssigneeProfile(MATE, Set.of("ppt"), 600, false),
                new AssigneeProfile(THIRD, Set.of("ppt"), 300, false)));
    }

    // ---------------------------------------------------------------------------
    // 생성할 때 바로 제안하는 경우
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("담당을 지정해 추가하면 PROPOSED 제안이 생기고 담당자는 아직 null")
    void directProposalOnCreate() throws Exception {
        String task = create(THIRD)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.assigneeMemberId").value((Object) null))
                .andReturn().getResponse().getContentAsString();
        long taskId = Long.parseLong(JsonPath.read(task, "$.id"));

        String offers = offers(taskId)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").isString())
                .andExpect(jsonPath("$[0].taskId").value(String.valueOf(taskId)))
                .andExpect(jsonPath("$[0].memberId").value("12"))
                .andExpect(jsonPath("$[0].status").value("PROPOSED"))
                .andExpect(jsonPath("$[0].reason").value("직접 지정한 담당 제안"))
                // 점수는 코드가 계산한다: 스킬 1개 5점 + 가용 300분
                .andExpect(jsonPath("$[0].score").value(10.0))
                .andExpect(jsonPath("$[0].scoreRuleVersion").value("assign-v2"))
                .andReturn().getResponse().getContentAsString();

        Map<String, Object> offer = JsonPath.read(offers, "$[0]");
        assertThat(offer).containsOnlyKeys("id", "taskId", "memberId", "status", "reason", "score",
                "scoreRuleVersion");
        assertThat(jdbc.queryForMap("select volunteered from task_assignments"))
                .containsEntry("volunteered", false);
        assertThat(currentAssignmentId(taskId)).isNull();
        // 제안만으로는 담당이 생기지 않으므로 이력도 늘지 않는다
        assertThat(eventKinds(taskId)).containsExactly("CREATED");
        // 가용 시간은 할 일 마감까지 센다
        assertThat(candidates.calls()).contains(new FakeAssigneeCandidatePort.Call(ROOM, DUE));
    }

    @Test
    @DisplayName("회의에서 자원한 사람에게는 바로 제안한다(volunteered=true)")
    void volunteerGetsProposal() {
        List<Long> created = creation.createFromMinutes(ROOM, 30L, 1, 40L, ME,
                List.of(candidate("c1", THIRD)), List.of());

        assertThat(jdbc.queryForMap("select task_id, member_id, status, reason, volunteered from task_assignments"))
                .containsEntry("task_id", created.get(0))
                .containsEntry("member_id", THIRD)
                .containsEntry("status", "PROPOSED")
                .containsEntry("reason", "회의에서 자원")
                .containsEntry("volunteered", true);
        assertThat(currentAssignmentId(created.get(0))).isNull();
    }

    @Test
    @DisplayName("같은 회의록 작업을 다시 확정해도 자원자 제안은 1개다")
    void volunteerProposalIsNotDuplicated() {
        creation.createFromMinutes(ROOM, 30L, 1, 40L, ME, List.of(candidate("c1", THIRD)), List.of());
        creation.createFromMinutes(ROOM, 30L, 1, 40L, ME, List.of(candidate("c1", THIRD)), List.of());

        assertThat(count("tasks")).isEqualTo(1);
        assertThat(count("task_assignments")).isEqualTo(1);
    }

    @Test
    @DisplayName("자원자가 방을 나갔으면 업무만 만든다")
    void volunteerWhoLeftIsSkipped() {
        List<Long> created = creation.createFromMinutes(ROOM, 30L, 1, 40L, ME,
                List.of(candidate("c1", LEFT)), List.of());

        assertThat(created).hasSize(1);
        assertThat(count("tasks")).isEqualTo(1);
        assertThat(count("task_assignments")).isZero();
    }

    @Test
    @DisplayName("나간 사람을 직접 지정하면 409이고 업무도 만들지 않는다")
    void directProposalToLeftMemberRejected() throws Exception {
        create(LEFT)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE"));

        assertThat(count("tasks")).isZero();
        assertThat(count("task_assignments")).isZero();
    }

    // ---------------------------------------------------------------------------
    // A064 수락·거절
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("본인이 수락하면 ACCEPTED, assigneeMemberId 갱신, ASSIGNED 이력")
    void accept() throws Exception {
        long taskId = createProposedTo(MATE);
        long offerId = openOfferId(taskId);
        currentMember.signIn(ROOM, MATE, false);

        String response = respond(ROOM, taskId, offerId, Map.of("decision", "ACCEPT"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(String.valueOf(offerId)))
                .andExpect(jsonPath("$.taskId").value(String.valueOf(taskId)))
                .andExpect(jsonPath("$.memberId").value("11"))
                .andExpect(jsonPath("$.status").value("ACCEPTED"))
                .andReturn().getResponse().getContentAsString();
        Map<String, Object> offer = JsonPath.read(response, "$");
        assertThat(offer).containsOnlyKeys("id", "taskId", "memberId", "status", "reason", "score",
                "scoreRuleVersion");

        mvc.perform(get("/api/v1/rooms/{r}/tasks/{t}", ROOM, taskId))
                .andExpect(jsonPath("$.assigneeMemberId").value("11"));
        assertThat(currentAssignmentId(taskId)).isEqualTo(offerId);
        // 응답 시각은 서버 시계가 아니라 방의 시각이다(F-17)
        assertThat(jdbc.queryForObject("select responded_at from task_assignments where id = ?", Timestamp.class,
                offerId).toInstant()).isEqualTo(NOW);
        assertThat(eventKinds(taskId)).containsExactly("CREATED", "ASSIGNED");
        assertThat(jdbc.queryForObject("select actor_member_id from task_events where kind = 'ASSIGNED'",
                Long.class)).isEqualTo(MATE);
    }

    @Test
    @DisplayName("본인이 아니면 방장이라도 403이고 제안은 그대로")
    void onlyTargetCanRespond() throws Exception {
        long taskId = createProposedTo(MATE);
        long offerId = openOfferId(taskId);

        for (boolean owner : new boolean[] {false, true}) {
            currentMember.signIn(ROOM, THIRD, owner);
            respond(ROOM, taskId, offerId, Map.of("decision", "ACCEPT"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        }

        assertThat(statusOf(offerId)).isEqualTo("PROPOSED");
        assertThat(currentAssignmentId(taskId)).isNull();
    }

    @Test
    @DisplayName("이미 응답한 제안은 409")
    void respondTwiceRejected() throws Exception {
        long taskId = createProposedTo(MATE);
        long offerId = openOfferId(taskId);
        currentMember.signIn(ROOM, MATE, false);
        respond(ROOM, taskId, offerId, Map.of("decision", "ACCEPT")).andExpect(status().isOk());

        for (String decision : List.of("ACCEPT", "REJECT")) {
            respond(ROOM, taskId, offerId, Map.of("decision", decision))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("INVALID_STATE"));
        }

        assertThat(statusOf(offerId)).isEqualTo("ACCEPTED");
        assertThat(eventKinds(taskId)).containsExactly("CREATED", "ASSIGNED");
    }

    @Test
    @DisplayName("거절하면 사유가 저장되고 새 제안은 생기지 않는다")
    void rejectKeepsReasonOnly() throws Exception {
        long taskId = createProposedTo(MATE);
        long offerId = openOfferId(taskId);
        currentMember.signIn(ROOM, MATE, false);

        respond(ROOM, taskId, offerId, Map.of("decision", "REJECT", "reason", "시험 기간이에요"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                // reason은 제안 이유다. 거절 사유로 덮어쓰지 않는다
                .andExpect(jsonPath("$.reason").value("직접 지정한 담당 제안"));

        assertThat(jdbc.queryForObject("select response_reason from task_assignments where id = ?", String.class,
                offerId)).isEqualTo("시험 기간이에요");
        assertThat(count("task_assignments")).isEqualTo(1);
        assertThat(currentAssignmentId(taskId)).isNull();
        assertThat(eventKinds(taskId)).containsExactly("CREATED");
    }

    @Test
    @DisplayName("취소된 업무의 제안을 수락하면 409이고 담당이 생기지 않는다")
    void acceptOnCancelledTaskRejected() throws Exception {
        long taskId = createProposedTo(MATE);
        long offerId = openOfferId(taskId);
        jdbc.update("update tasks set status = 'CANCELLED' where id = ?", taskId);
        currentMember.signIn(ROOM, MATE, false);

        respond(ROOM, taskId, offerId, Map.of("decision", "ACCEPT"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE"));

        assertThat(statusOf(offerId)).isEqualTo("PROPOSED");
        assertThat(currentAssignmentId(taskId)).isNull();
    }

    @Test
    @DisplayName("DONE 업무의 제안을 수락하면 409 INVALID_STATE이고 담당이 생기지 않는다")
    void acceptOnDoneTaskRejected() throws Exception {
        long taskId = createProposedTo(MATE);
        long offerId = openOfferId(taskId);
        jdbc.update("update tasks set status = 'DONE' where id = ?", taskId);
        currentMember.signIn(ROOM, MATE, false);

        respond(ROOM, taskId, offerId, Map.of("decision", "ACCEPT"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE"));

        assertThat(statusOf(offerId)).isEqualTo("PROPOSED");
        assertThat(currentAssignmentId(taskId)).isNull();
        assertThat(eventKinds(taskId)).containsExactly("CREATED");
    }

    @Test
    @DisplayName("DONE 업무의 제안은 거절할 수 있다")
    void rejectOnDoneTaskAllowed() throws Exception {
        long taskId = createProposedTo(MATE);
        long offerId = openOfferId(taskId);
        jdbc.update("update tasks set status = 'DONE' where id = ?", taskId);
        currentMember.signIn(ROOM, MATE, false);

        respond(ROOM, taskId, offerId, Map.of("decision", "REJECT"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"));

        assertThat(statusOf(offerId)).isEqualTo("REJECTED");
        assertThat(currentAssignmentId(taskId)).isNull();
    }

    @Test
    @DisplayName("응답 본문이 잘못됐거나 Idempotency-Key가 없거나 공백이면 400")
    void invalidResponseRequestRejected() throws Exception {
        long taskId = createProposedTo(MATE);
        long offerId = openOfferId(taskId);
        currentMember.signIn(ROOM, MATE, false);

        List<Map<String, Object>> invalid = List.of(
                Map.of(),
                Map.of("decision", "MAYBE"),
                Map.of("decision", 0),
                Map.of("decision", "ACCEPT", "memberId", "12"));
        for (Map<String, Object> body : invalid) {
            respond(ROOM, taskId, offerId, body)
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        }
        String path = "/api/v1/rooms/{r}/tasks/{t}/assignment-offers/{o}/response";
        String accept = json.writeValueAsString(Map.of("decision", "ACCEPT"));
        mvc.perform(post(path, ROOM, taskId, offerId).contentType(MediaType.APPLICATION_JSON).content(accept))
                .andExpect(status().isBadRequest());
        mvc.perform(post(path, ROOM, taskId, offerId).header("Idempotency-Key", "  ")
                        .contentType(MediaType.APPLICATION_JSON).content(accept))
                .andExpect(status().isBadRequest());

        assertThat(statusOf(offerId)).isEqualTo("PROPOSED");
    }

    @Test
    @DisplayName("다른 방의 offerId는 404")
    void offerOfAnotherRoomNotFound() throws Exception {
        long taskId = createProposedTo(MATE);
        long offerId = openOfferId(taskId);
        long otherTaskOfSameRoom = createTask();
        // 두 방 모두의 구성원이고 제안 대상 본인이어도, URL의 방·업무와 제안이 다르면 없는 것으로 답한다
        currentMember.signIn(ROOM, MATE, false);
        currentMember.signIn(OTHER_ROOM, MATE, false);
        clock.setRoomNow(OTHER_ROOM, NOW);
        clock.setRoomZone(OTHER_ROOM, ZoneId.of("Asia/Seoul"));

        assertNotFound(respond(OTHER_ROOM, taskId, offerId, Map.of("decision", "ACCEPT")));
        assertNotFound(respond(ROOM, otherTaskOfSameRoom, offerId, Map.of("decision", "ACCEPT")));
        assertNotFound(respond(ROOM, taskId, 999, Map.of("decision", "ACCEPT")));
        assertNotFound(mvc.perform(get("/api/v1/rooms/{r}/tasks/{t}/assignment-offers", OTHER_ROOM, taskId)));

        assertThat(statusOf(offerId)).isEqualTo("PROPOSED");
    }

    @Test
    @DisplayName("방 구성원이 아니면 제안 이력과 응답 모두 403, 인증하지 않으면 401")
    void nonMemberAndUnauthenticatedRejected() throws Exception {
        long taskId = createProposedTo(MATE);
        long offerId = openOfferId(taskId);

        mvc.perform(get("/api/v1/rooms/{r}/tasks/{t}/assignment-offers", OTHER_ROOM, taskId))
                .andExpect(status().isForbidden());
        respond(OTHER_ROOM, taskId, offerId, Map.of("decision", "ACCEPT")).andExpect(status().isForbidden());

        currentMember.signOut();
        offers(taskId).andExpect(status().isUnauthorized());
        respond(ROOM, taskId, offerId, Map.of("decision", "ACCEPT")).andExpect(status().isUnauthorized());

        assertThat(statusOf(offerId)).isEqualTo("PROPOSED");
    }

    // ---------------------------------------------------------------------------
    // 순위(A094가 쓴다)
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("거절한 사람은 순위에서 빠진다")
    void rejectedMemberExcludedFromRank() throws Exception {
        long taskId = createProposedTo(MATE);
        assertThat(rankedIds(taskId)).containsExactly(MATE, THIRD, ME);

        rejectOpenOffer(taskId, MATE);

        assertThat(rankedIds(taskId)).containsExactly(THIRD, ME);
        // 거절은 그 업무에만 적용한다
        assertThat(rankedIds(createTask())).containsExactly(MATE, THIRD, ME);
    }

    @Test
    @DisplayName("전원 거절이면 순위가 비고 미배정")
    void everyoneRejected() throws Exception {
        long taskId = createTask();
        for (long memberId : new long[] {MATE, THIRD, ME}) {
            assignments.proposeByAgent(ROOM, taskId, memberId, "에이전트 제안");
            rejectOpenOffer(taskId, memberId);
        }

        assertThat(assignments.rank(ROOM, taskId)).isEmpty();
        assertThat(currentAssignmentId(taskId)).isNull();
        assertThat(count("task_assignments")).isEqualTo(3);
        assertThatConflict(() -> assignments.proposeByAgent(ROOM, taskId, MATE, "다시 제안"));
    }

    @Test
    @DisplayName("현재 수락한 담당자는 순위에서 빠진다")
    void currentAssigneeExcludedFromRank() throws Exception {
        long taskId = createProposedTo(MATE);
        acceptOpenOffer(taskId, MATE);

        assertThat(rankedIds(taskId)).containsExactly(THIRD, ME);
        assertThatConflict(() -> assignments.proposeByAgent(ROOM, taskId, MATE, "같은 사람에게"));
    }

    @Test
    @DisplayName("업무량이 순위에 반영된다")
    void workloadAffectsRank() throws Exception {
        long busy = createTaskOf(600);
        acceptedBy(busy, MATE);

        List<Ranked> ranked = assignments.rank(ROOM, createTask());

        // MATE는 15 - 10 = 5점이 되어 ME와 동점이고, 동점은 memberId 순이다
        assertThat(ranked).extracting(Ranked::memberId, Ranked::assignedMinutes, Ranked::score)
                .containsExactly(
                        org.assertj.core.api.Assertions.tuple(THIRD, 0, 10.0),
                        org.assertj.core.api.Assertions.tuple(ME, 0, 5.0),
                        org.assertj.core.api.Assertions.tuple(MATE, 600, 5.0));
    }

    @Test
    @DisplayName("업무량에는 수락한 활성 미완료 업무만 넣는다(DONE·CANCELLED·비활성·응답 전 제안 제외)")
    void workloadCountsOnlyOpenAcceptedTasks() throws Exception {
        long done = createTaskOf(600);
        long cancelled = createTaskOf(600);
        long inactive = createTaskOf(600);
        for (long taskId : new long[] {done, cancelled, inactive}) {
            acceptedBy(taskId, MATE);
        }
        jdbc.update("update tasks set status = 'DONE' where id = ?", done);
        jdbc.update("update tasks set status = 'CANCELLED' where id = ?", cancelled);
        jdbc.update("update tasks set is_active = false where id = ?", inactive);
        // 응답하지 않은 제안
        assignments.proposeByAgent(ROOM, createTaskOf(600), MATE, "응답 전");
        // 진행 중인 수락 업무 두 건은 합산한다
        acceptedBy(createTaskOf(60), THIRD);
        long inProgress = createTaskOf(120);
        acceptedBy(inProgress, THIRD);
        jdbc.update("update tasks set status = 'IN_PROGRESS' where id = ?", inProgress);

        List<Ranked> ranked = assignments.rank(ROOM, createTask());

        assertThat(ranked).filteredOn(r -> r.memberId() == MATE).extracting(Ranked::assignedMinutes)
                .containsExactly(0);
        assertThat(ranked).filteredOn(r -> r.memberId() == THIRD).extracting(Ranked::assignedMinutes)
                .containsExactly(180);
    }

    @Test
    @DisplayName("다른 방의 업무는 순위와 에이전트 제안 모두 404")
    void rankOfAnotherRoomNotFound() throws Exception {
        long taskId = createTask();
        clock.setRoomNow(OTHER_ROOM, NOW);
        clock.setRoomZone(OTHER_ROOM, ZoneId.of("Asia/Seoul"));
        candidates.setProfiles(OTHER_ROOM, List.of(new AssigneeProfile(MATE, Set.of("ppt"), 600, false)));

        assertApiError(() -> assignments.rank(OTHER_ROOM, taskId), ErrorCode.RESOURCE_NOT_FOUND);
        assertApiError(() -> assignments.proposeByAgent(OTHER_ROOM, taskId, MATE, "다른 방"),
                ErrorCode.RESOURCE_NOT_FOUND);
        assertThat(count("task_assignments")).isZero();
    }

    // ---------------------------------------------------------------------------
    // 에이전트 제안(A101이 쓴다)
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("에이전트 제안은 1위만 받는다(2위는 409)")
    void agentProposalOnlyForTopRank() throws Exception {
        long taskId = createTask();

        assertThatConflict(() -> assignments.proposeByAgent(ROOM, taskId, THIRD, "2위에게"));
        assertThatConflict(() -> assignments.proposeByAgent(ROOM, taskId, LEFT, "나간 사람에게"));
        assertThat(count("task_assignments")).isZero();

        String offer = json.writeValueAsString(assignments.proposeByAgent(ROOM, taskId, MATE, "발표 자료 경험"));

        assertThat(JsonPath.<String>read(offer, "$.memberId")).isEqualTo("11");
        assertThat(JsonPath.<String>read(offer, "$.status")).isEqualTo("PROPOSED");
        assertThat(JsonPath.<String>read(offer, "$.reason")).isEqualTo("발표 자료 경험");
        assertThat(JsonPath.<Double>read(offer, "$.score")).isEqualTo(15.0);
        assertThat(currentAssignmentId(taskId)).isNull();
    }

    @Test
    @DisplayName("열린 제안이 있으면 에이전트 제안은 409")
    void agentProposalRejectedWhileOfferOpen() throws Exception {
        long taskId = createProposedTo(THIRD);

        // 1위에게 하는 제안이어도 열린 제안이 있으면 거절한다
        assertThatConflict(() -> assignments.proposeByAgent(ROOM, taskId, MATE, "겹치는 제안"));
        assertThat(count("task_assignments")).isEqualTo(1);
    }

    // 담당 교체는 재배분 투표(F-11)를 거쳐야 한다. AI가 혼자 제안해 담당이 바뀌는 길을 막는다
    @Test
    @DisplayName("담당자가 수락한 업무에는 에이전트 제안이 409이고 제안 행이 늘지 않는다")
    void agentProposalRejectedForAssignedTask() throws Exception {
        long taskId = createProposedTo(MATE);
        acceptOpenOffer(taskId, MATE);
        long accepted = currentAssignmentId(taskId);
        // 담당자를 뺀 순위의 1위여도 받지 않는다
        assertThat(rankedIds(taskId)).first().isEqualTo(THIRD);

        assertThatConflict(() -> assignments.proposeByAgent(ROOM, taskId, THIRD, "담당 교체"));

        assertThat(count("task_assignments")).isEqualTo(1);
        assertThat(currentAssignmentId(taskId)).isEqualTo(accepted);
    }

    @Test
    @DisplayName("DONE·CANCELLED 업무에는 에이전트 제안이 409")
    void agentProposalRejectedForClosedTask() throws Exception {
        for (String closed : List.of("DONE", "CANCELLED")) {
            long taskId = createTask();
            jdbc.update("update tasks set status = ? where id = ?", closed, taskId);

            assertThatConflict(() -> assignments.proposeByAgent(ROOM, taskId, MATE, "끝난 업무"));
        }
        assertThat(count("task_assignments")).isZero();
    }

    @Test
    @DisplayName("새 담당이 수락하면 기존 수락은 SUPERSEDED, HANDED_OVER 이력")
    void handover() throws Exception {
        long taskId = createProposedTo(MATE);
        long first = openOfferId(taskId);
        acceptOpenOffer(taskId, MATE);
        assignments.proposeDirect(ROOM, taskId, THIRD, "담당 교체", false);
        long second = openOfferId(taskId);
        // 수락 전까지는 기존 담당을 유지한다
        assertThat(currentAssignmentId(taskId)).isEqualTo(first);

        acceptOpenOffer(taskId, THIRD);

        assertThat(statusOf(first)).isEqualTo("SUPERSEDED");
        assertThat(statusOf(second)).isEqualTo("ACCEPTED");
        assertThat(jdbc.queryForObject("select ended_at from task_assignments where id = ?", Timestamp.class, first)
                .toInstant()).isEqualTo(NOW);
        assertThat(currentAssignmentId(taskId)).isEqualTo(second);
        assertThat(eventKinds(taskId)).containsExactly("CREATED", "ASSIGNED", "HANDED_OVER");

        String offers = offers(taskId).andReturn().getResponse().getContentAsString();
        assertThat(JsonPath.<List<String>>read(offers, "$[*].status"))
                .containsExactlyInAnyOrder("SUPERSEDED", "ACCEPTED");
    }

    // ---------------------------------------------------------------------------
    // 동시 응답
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("동시에 두 번 수락하면 하나만 성공한다")
    void concurrentAccept() throws Exception {
        long taskId = createProposedTo(MATE);
        long offerId = openOfferId(taskId);

        List<Throwable> failures = respondConcurrently(taskId, offerId, true, true);

        assertThat(failures).singleElement().isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_STATE));
        assertThat(statusOf(offerId)).isEqualTo("ACCEPTED");
        assertThat(currentAssignmentId(taskId)).isEqualTo(offerId);
        assertThat(eventKinds(taskId)).containsExactly("CREATED", "ASSIGNED");
    }

    @Test
    @DisplayName("수락과 거절이 동시에 오면 하나만 성공하고 최종 상태가 일치한다")
    void concurrentAcceptAndReject() throws Exception {
        long taskId = createProposedTo(MATE);
        long offerId = openOfferId(taskId);

        List<Throwable> failures = respondConcurrently(taskId, offerId, true, false);

        assertThat(failures).singleElement().isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_STATE));
        if (statusOf(offerId).equals("ACCEPTED")) {
            assertThat(currentAssignmentId(taskId)).isEqualTo(offerId);
            assertThat(eventKinds(taskId)).containsExactly("CREATED", "ASSIGNED");
        } else {
            assertThat(statusOf(offerId)).isEqualTo("REJECTED");
            assertThat(currentAssignmentId(taskId)).isNull();
            assertThat(eventKinds(taskId)).containsExactly("CREATED");
        }
    }

    @Test
    @DisplayName("같은 회의록 작업을 동시에 두 번 확정하면 하나만 성공하고 업무는 1건이다")
    void concurrentCreateFromMinutes() throws Exception {
        // reset은 agent_runs를 비우지 않는다. 앞선 테스트의 실행이 남으면 행 수를 셀 수 없고, 같은 키(30:1)면 새로 생기지도 않는다
        jdbc.execute("truncate table agent_runs cascade");
        Callable<Object> confirm = () -> creation.createFromMinutes(ROOM, 30L, 1, 40L, ME,
                List.of(candidate("c1", null)), List.of());

        // share 잠금은 조회는 허용하고 INSERT만 막는다. 두 요청이 모두 "아직 없음"을 확인한 뒤에 겹치게 된다
        List<Throwable> failures = runConcurrently("lock table tasks in share mode", confirm, confirm);

        assertThat(failures).singleElement().isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_STATE));
        assertThat(count("tasks")).isEqualTo(1);
        assertThat(count("task_steps")).isEqualTo(1);
        assertThat(count("task_events")).isEqualTo(1);
        // 자원자가 없어 담당 제안 실행(MINUTES_READY)이 생긴다. 뒤처진 요청은 롤백되므로 1건뿐이어야 한다
        assertThat(count("agent_runs")).isEqualTo(1);
    }

    @Test
    @DisplayName("에이전트 제안이 동시에 두 번 오면 하나만 성공하고 제안은 1개다")
    void concurrentProposeByAgent() throws Exception {
        long taskId = createTask();
        Callable<Object> propose = () -> assignments.proposeByAgent(ROOM, taskId, MATE, "에이전트 제안");

        List<Throwable> failures = runConcurrently(lockTaskSql(taskId), propose, propose);

        assertThat(failures).singleElement().isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo(ErrorCode.INVALID_STATE));
        assertThat(count("task_assignments")).isEqualTo(1);
    }

    // 두 응답을 겹쳐 실행하고 실패한 쪽의 예외를 돌려준다
    private List<Throwable> respondConcurrently(long taskId, long offerId, boolean first, boolean second)
            throws Exception {
        return runConcurrently(lockTaskSql(taskId), responding(taskId, offerId, first),
                responding(taskId, offerId, second));
    }

    private Callable<Object> responding(long taskId, long offerId, boolean accept) {
        return () -> assignments.respond(ROOM, taskId, offerId, MATE, accept, null);
    }

    private static String lockTaskSql(long taskId) {
        return "select id from tasks where id = " + taskId + " for update";
    }

    /**
     * 두 호출을 겹쳐 실행하고 실패한 쪽의 예외를 돌려준다.
     * 다른 연결로 먼저 잠가 두면, 두 요청이 모두 잠금 앞에서 기다리게 되어 실제로 겹친다.
     */
    private List<Throwable> runConcurrently(String lockSql, Callable<?> first, Callable<?> second)
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try (Connection lock = dataSource.getConnection()) {
            lock.setAutoCommit(false);
            List<Future<?>> futures = new ArrayList<>();
            try (Statement statement = lock.createStatement()) {
                statement.execute(lockSql);
                futures.add(pool.submit(first));
                futures.add(pool.submit(second));
                awaitLockWaiters(futures);
            } finally {
                lock.commit();
                lock.setAutoCommit(true);
            }

            List<Throwable> failures = new ArrayList<>();
            for (Future<?> future : futures) {
                try {
                    future.get(10, TimeUnit.SECONDS);
                } catch (ExecutionException e) {
                    failures.add(e.getCause());
                }
            }
            return failures;
        } finally {
            pool.shutdownNow();
        }
    }

    // 두 요청이 잠금을 기다리거나 끝날 때까지 본다. 잠그지 않는 구현이면 바로 끝나고, 결과 단언에서 걸린다
    private void awaitLockWaiters(List<Future<?>> futures) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline && !futures.stream().allMatch(Future::isDone)) {
            Integer waiting = jdbc.queryForObject("select count(*) from pg_stat_activity "
                    + "where wait_event_type = 'Lock' and datname = current_database()", Integer.class);
            if (waiting >= 2) {
                return;
            }
            TimeUnit.MILLISECONDS.sleep(20);
        }
    }

    // ---------------------------------------------------------------------------
    // 준비용 도우미
    // ---------------------------------------------------------------------------

    private static Map<String, Object> input(int estimatedMinutes) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("title", "발표 자료 만들기");
        body.put("dueAt", DUE.toString());
        body.put("requiredSkills", List.of("ppt"));
        body.put("estimatedMinutes", estimatedMinutes);
        body.put("stepTexts", List.of("목차 잡기"));
        return body;
    }

    private static MinutesCandidate candidate(String key, Long volunteerMemberId) {
        return new MinutesCandidate(key, "회의 업무 " + key, null, volunteerMemberId, DUE, List.of("ppt"), 60,
                List.of("조사"), List.of());
    }

    private ResultActions postTask(Map<String, Object> body) throws Exception {
        return mvc.perform(post("/api/v1/rooms/{r}/tasks", ROOM)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    private ResultActions create(long proposeToMemberId) throws Exception {
        Map<String, Object> body = input(90);
        body.put("proposeToMemberId", String.valueOf(proposeToMemberId));
        return postTask(body);
    }

    private long createProposedTo(long memberId) throws Exception {
        return id(create(memberId));
    }

    private long createTask() throws Exception {
        return createTaskOf(90);
    }

    private long createTaskOf(int estimatedMinutes) throws Exception {
        return id(postTask(input(estimatedMinutes)));
    }

    private static long id(ResultActions created) throws Exception {
        String body = created.andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
        return Long.parseLong(JsonPath.read(body, "$.id"));
    }

    private ResultActions offers(long taskId) throws Exception {
        return mvc.perform(get("/api/v1/rooms/{r}/tasks/{t}/assignment-offers", ROOM, taskId));
    }

    private ResultActions respond(long roomId, long taskId, long offerId, Map<String, Object> body)
            throws Exception {
        return mvc.perform(post("/api/v1/rooms/{r}/tasks/{t}/assignment-offers/{o}/response", roomId, taskId, offerId)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    private void acceptOpenOffer(long taskId, long memberId) {
        assignments.respond(ROOM, taskId, openOfferId(taskId), memberId, true, null);
    }

    private void rejectOpenOffer(long taskId, long memberId) {
        assignments.respond(ROOM, taskId, openOfferId(taskId), memberId, false, null);
    }

    // 업무량 준비용. 순위와 상관없이 담당을 정해야 하므로 SQL로 넣는다
    private void acceptedBy(long taskId, long memberId) {
        Long assignmentId = jdbc.queryForObject("insert into task_assignments (task_id, member_id, status, reason, "
                + "score_snapshot, volunteered, proposed_at, responded_at, created_at, updated_at) "
                + "values (?, ?, 'ACCEPTED', '테스트 준비', "
                + "'{\"score\":1.0,\"ruleVersion\":\"assign-v1\",\"skillMatch\":0,\"availableMinutes\":0,"
                + "\"assignedMinutes\":0}'::jsonb, false, now(), now(), now(), now()) returning id",
                Long.class, taskId, memberId);
        jdbc.update("update tasks set current_assignment_id = ? where id = ?", assignmentId, taskId);
    }

    private long openOfferId(long taskId) {
        return jdbc.queryForObject("select id from task_assignments where task_id = ? and status = 'PROPOSED'",
                Long.class, taskId);
    }

    private String statusOf(long offerId) {
        return jdbc.queryForObject("select status from task_assignments where id = ?", String.class, offerId);
    }

    private Long currentAssignmentId(long taskId) {
        return jdbc.queryForObject("select current_assignment_id from tasks where id = ?", Long.class, taskId);
    }

    private List<String> eventKinds(long taskId) {
        return jdbc.queryForList("select kind from task_events where task_id = ? order by id", String.class, taskId);
    }

    private List<Long> rankedIds(long taskId) {
        return assignments.rank(ROOM, taskId).stream().map(Ranked::memberId).toList();
    }

    private int count(String table) {
        return jdbc.queryForObject("select count(*) from " + table, Integer.class);
    }

    private static void assertNotFound(ResultActions result) throws Exception {
        result.andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
    }

    private static void assertThatConflict(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertApiError(call, ErrorCode.INVALID_STATE);
    }

    private static void assertApiError(org.assertj.core.api.ThrowableAssert.ThrowingCallable call,
            ErrorCode code) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo(code));
    }
}
