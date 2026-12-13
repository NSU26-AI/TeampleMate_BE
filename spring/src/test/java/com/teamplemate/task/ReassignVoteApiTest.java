/*
 * 재배분 투표 생성 도구(A102 create_reassign_vote)의 수용 기준을 고정하는 통합 테스트(이슈 #28 작업 6).
 * 기준: task-6-brief, API 명세 A102, openapi Operation102Request·ReassignVote·VoteOptionInput·Vote.
 *
 * 투표 엔진은 A 도메인 소유라 FakeReassignVotePort로 대신하고, 투표 메시지는 messages 테이블의 결과로 확인한다.
 * 거절된 요청은 투표도 메시지도 만들지 않아야 한다(assertNothingCreated).
 * 실행 하나에는 쓰기 한도가 있으므로 요청마다 새 실행을 만든다. 시각은 방 시계(NOW)로 고정한다.
 */
package com.teamplemate.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.task.port.AssigneeCandidatePort.AssigneeProfile;
import com.teamplemate.task.port.FakeAssigneeCandidatePort;
import com.teamplemate.task.port.FakeReassignVotePort;
import com.teamplemate.task.port.ReassignVotePort;
import com.teamplemate.task.port.ReassignVotePort.Action;
import com.teamplemate.task.service.TaskAssignmentService;
import com.teamplemate.task.service.TaskCreationService;
import com.teamplemate.task.service.TaskCreationService.NewTaskCommand;
import jakarta.servlet.Filter;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.ServletContextInitializer;
import org.springframework.boot.web.servlet.ServletContextInitializerBeans;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
@TestPropertySource(properties = "teamplemate.internal.service-token=" + ReassignVoteApiTest.TOKEN)
class ReassignVoteApiTest {

    static final String TOKEN = "test-internal-service-token";

    private static final long ROOM = 1L;
    private static final long OTHER_ROOM = 2L;
    private static final long ME = 10L;
    private static final long MATE = 11L;
    private static final long STRANGER = 99L;
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");
    private static final Instant DUE = Instant.parse("2026-12-15T00:00:00Z");
    private static final Instant CLOSES = Instant.parse("2026-12-14T12:00:00Z");
    private static final Instant NEW_DUE = Instant.parse("2026-12-17T00:00:00Z");
    private static final String TITLE = "발표 자료 만들기";

    private final JsonMapper json = new JsonMapper();
    private final WebApplicationContext context;
    private final MockMvc mvc;
    private final JdbcTemplate jdbc;
    private final TaskCreationService creation;
    private final TaskAssignmentService assignments;
    private final FakeCurrentMemberPort currentMember;
    private final FakeRoomClockPort clock;
    private final FakeAssigneeCandidatePort candidates;
    private final FakeReassignVotePort votes;

    @Autowired
    ReassignVoteApiTest(WebApplicationContext context, JdbcTemplate jdbc, TaskCreationService creation,
            TaskAssignmentService assignments, FakeCurrentMemberPort currentMember, FakeRoomClockPort clock,
            FakeAssigneeCandidatePort candidates, FakeReassignVotePort votes) {
        this.context = context;
        this.mvc = mockMvcWithFilters(context);
        this.jdbc = jdbc;
        this.creation = creation;
        this.assignments = assignments;
        this.currentMember = currentMember;
        this.clock = clock;
        this.candidates = candidates;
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
        jdbc.execute("truncate table followups, messages, agent_steps, agent_runs, task_rubric_links, "
                + "task_events, task_steps, task_assignments, tasks restart identity cascade");
        currentMember.clear();
        clock.clear();
        candidates.clear();
        votes.clear();
        for (long roomId : new long[] {ROOM, OTHER_ROOM}) {
            clock.setRoomNow(roomId, NOW);
            clock.setRoomZone(roomId, ZoneId.of("Asia/Seoul"));
            candidates.setProfiles(roomId, List.of(
                    new AssigneeProfile(ME, Set.of(), 300, false),
                    new AssigneeProfile(MATE, Set.of(), 300, false)));
        }
    }

    // ---------------------------------------------------------------------------
    // 성공
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("성공하면 200 Vote(REASSIGN, ‘{할 일}’ 재배분, 득표 0, 내 선택·당선 없음)")
    void respondsVote() throws Exception {
        long taskId = assignedTask(ROOM, MATE);

        send(request(ROOM, newRun(ROOM), taskId, options(taskId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value("1"))
                .andExpect(jsonPath("$.roomId").value("1"))
                .andExpect(jsonPath("$.kind").value("REASSIGN"))
                .andExpect(jsonPath("$.title").value("‘" + TITLE + "’ 재배분"))
                .andExpect(jsonPath("$.status").value("OPEN"))
                .andExpect(jsonPath("$.closesAt").value(CLOSES.toString()))
                .andExpect(jsonPath("$.options.length()").value(3))
                .andExpect(jsonPath("$.options[0].id").value("1"))
                .andExpect(jsonPath("$.options[0].label").value("마감 미루기"))
                .andExpect(jsonPath("$.options[0].action").value("POSTPONE"))
                .andExpect(jsonPath("$.options[0].count").value(0))
                .andExpect(jsonPath("$.options[1].action").value("HANDOVER"))
                .andExpect(jsonPath("$.options[2].action").value("REDUCE_SCOPE"))
                .andExpect(jsonPath("$.myOptionId").value((Object) null))
                .andExpect(jsonPath("$.winningOptionId").value((Object) null))
                .andExpect(jsonPath("$.needsOwnerResolution").value(false));
    }

    @Test
    @DisplayName("성공하면 검증한 방·할 일·마감·선택지 매개변수를 투표 포트에 넘긴다")
    void passesArgumentsToVotePort() throws Exception {
        long taskId = assignedTask(ROOM, MATE);
        long firstStep = stepIds(taskId).getFirst();

        send(request(ROOM, newRun(ROOM), taskId, options(taskId))).andExpect(status().isOk());

        assertThat(votes.calls()).hasSize(1);
        FakeReassignVotePort.Call call = votes.calls().getFirst();
        assertThat(call.roomId()).isEqualTo(ROOM);
        assertThat(call.taskId()).isEqualTo(taskId);
        assertThat(call.closesAt()).isEqualTo(CLOSES);
        assertThat(call.options().values()).containsExactly(
                new ReassignVotePort.Option("마감 미루기", Action.POSTPONE, NEW_DUE, null, null, null),
                new ReassignVotePort.Option("담당 바꾸기", Action.HANDOVER, null, ME, null, null),
                new ReassignVotePort.Option("범위 줄이기", Action.REDUCE_SCOPE, null, null,
                        List.of(firstStep), List.of("핵심 장표만")));
    }

    @Test
    @DisplayName("성공하면 팀 대화에 VOTE 메시지 1건(voteId, 실행 ID)과 쓰기 step 1건이 남는다")
    void announcesVoteInTeamChat() throws Exception {
        long taskId = assignedTask(ROOM, MATE);
        long runId = newRun(ROOM);
        Map<String, Object> body = request(ROOM, runId, taskId, options(taskId));
        body.put("reasonSummary", "진행이 막혀 재배분 투표를 열었습니다.");

        send(body).andExpect(status().isOk());

        assertThat(count("messages")).isOne();
        Map<String, Object> message = jdbc.queryForMap("select * from messages");
        assertThat(message)
                .containsEntry("room_id", ROOM)
                .containsEntry("visibility", "TEAM")
                .containsEntry("sender_kind", "AGENT")
                .containsEntry("sender_member_id", null)
                .containsEntry("kind", "VOTE")
                .containsEntry("vote_id", 1L)
                .containsEntry("agent_run_id", runId);
        assertThat(jdbc.queryForMap("select tool_name, result_code, is_write, reason_summary from agent_steps "
                + "where run_id = ?", runId))
                .containsEntry("tool_name", "create_reassign_vote")
                .containsEntry("result_code", "OK")
                .containsEntry("is_write", true)
                .containsEntry("reason_summary", "진행이 막혀 재배분 투표를 열었습니다.");
    }

    // ---------------------------------------------------------------------------
    // 할 일 상태와 방 거절
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("담당자가 없거나 완료·취소·비활성인 할 일은 409 INVALID_STATE, 투표·메시지 없음")
    void closedOrUnassignedTaskRejected() throws Exception {
        long unassigned = createTask(ROOM);
        long done = assignedTask(ROOM, MATE);
        long cancelled = assignedTask(ROOM, MATE);
        long inactive = assignedTask(ROOM, MATE);
        jdbc.update("update tasks set status = 'DONE' where id = ?", done);
        jdbc.update("update tasks set status = 'CANCELLED' where id = ?", cancelled);
        jdbc.update("update tasks set is_active = false where id = ?", inactive);

        for (long taskId : new long[] {unassigned, done, cancelled, inactive}) {
            assertError(send(request(ROOM, newRun(ROOM), taskId, options(taskId))), 409, "INVALID_STATE");
        }

        assertNothingCreated();
    }

    @Test
    @DisplayName("다른 방의 할 일이나 없는 할 일은 404, 투표·메시지 없음")
    void otherRoomTaskHidden() throws Exception {
        long other = assignedTask(OTHER_ROOM, MATE);

        for (long taskId : new long[] {other, 999_999L}) {
            assertError(send(request(ROOM, newRun(ROOM), taskId, options(other))), 404, "RESOURCE_NOT_FOUND");
        }

        assertNothingCreated();
    }

    // ---------------------------------------------------------------------------
    // 선택지 구성 거절(400)
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("선택지가 3개가 아니거나 동작이 겹치거나 ADOPT_RULE이면 400, 투표·메시지 없음")
    void wrongOptionSetRejected() throws Exception {
        long taskId = assignedTask(ROOM, MATE);
        List<Map<String, Object>> two = options(taskId).subList(0, 2);
        List<Map<String, Object>> four = new ArrayList<>(options(taskId));
        four.add(options(taskId).getFirst());
        List<Map<String, Object>> duplicated = options(taskId);
        duplicated.set(1, options(taskId).getFirst());
        List<Map<String, Object>> adoptRule = options(taskId);
        adoptRule.set(2, option("규칙 채택", "ADOPT_RULE"));

        for (List<Map<String, Object>> wrong : List.of(two, four, duplicated, adoptRule)) {
            send(request(ROOM, newRun(ROOM), taskId, wrong)).andExpect(status().isBadRequest());
        }

        assertNothingCreated();
    }

    @Test
    @DisplayName("동작과 관계없는 매개변수·필수 매개변수 누락·빈 label·모르는 필드는 400")
    void wrongParametersRejected() throws Exception {
        long taskId = assignedTask(ROOM, MATE);
        // {선택지 위치, 필드, 넣을 값}. 값이 null 이면 그 필드를 지운다
        Object[][] changes = {
                {0, "targetMemberId", String.valueOf(ME)},
                {1, "newDueAt", NEW_DUE.toString()},
                {2, "newDueAt", NEW_DUE.toString()},
                {0, "newDueAt", null},
                {1, "targetMemberId", null},
                {2, "remainingStepIds", null},
                {2, "newStepTexts", null},
                {0, "label", " "},
                {0, "count", 3},
        };

        for (Object[] change : changes) {
            List<Map<String, Object>> wrong = options(taskId);
            Map<String, Object> target = wrong.get((int) change[0]);
            if (change[2] == null) {
                target.remove((String) change[1]);
            } else {
                target.put((String) change[1], change[2]);
            }
            send(request(ROOM, newRun(ROOM), taskId, wrong)).andExpect(status().isBadRequest());
        }

        assertNothingCreated();
    }

    // ---------------------------------------------------------------------------
    // 값 검증 거절. 브리프가 코드를 정하지 않아 400 또는 409만 확인한다
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("closesAt이 지금이거나 과거면 거절, 투표·메시지 없음")
    void closesAtMustBeFuture() throws Exception {
        long taskId = assignedTask(ROOM, MATE);

        for (Instant closesAt : new Instant[] {NOW, NOW.minusSeconds(1)}) {
            Map<String, Object> body = request(ROOM, newRun(ROOM), taskId, options(taskId));
            vote(body).put("closesAt", closesAt.toString());
            assertRejected(send(body));
        }

        assertNothingCreated();
    }

    @Test
    @DisplayName("newDueAt이 현재 마감과 같거나 이르면 거절, 투표·메시지 없음")
    void newDueAtMustBeLaterThanDue() throws Exception {
        long taskId = assignedTask(ROOM, MATE);

        for (Instant newDueAt : new Instant[] {DUE, DUE.minusSeconds(1)}) {
            List<Map<String, Object>> wrong = options(taskId);
            wrong.get(0).put("newDueAt", newDueAt.toString());
            assertRejected(send(request(ROOM, newRun(ROOM), taskId, wrong)));
        }

        assertNothingCreated();
    }

    @Test
    @DisplayName("newDueAt이 방의 현재 시각보다 이전이면 현재 마감보다 늦어도 400 VALIDATION_ERROR, 투표·메시지 없음")
    void newDueAtMustNotBeInThePast() throws Exception {
        long taskId = assignedTask(ROOM, MATE);
        // 마감이 이미 지난 할 일. 마감(이틀 전)보다는 늦고 지금보다는 이른 시각으로 미루려 한다
        jdbc.update("update tasks set due_at = ?::timestamptz where id = ?",
                NOW.minusSeconds(2 * 86_400).toString(), taskId);
        List<Map<String, Object>> wrong = options(taskId);
        wrong.get(0).put("newDueAt", NOW.minusSeconds(86_400).toString());

        assertError(send(request(ROOM, newRun(ROOM), taskId, wrong)), 400, "VALIDATION_ERROR");

        assertNothingCreated();
    }

    @Test
    @DisplayName("targetMemberId가 활성 후보가 아니거나 현재 담당자면 거절, 투표·메시지 없음")
    void targetMustBeOtherActiveMember() throws Exception {
        long taskId = assignedTask(ROOM, MATE);

        for (long target : new long[] {STRANGER, MATE}) {
            List<Map<String, Object>> wrong = options(taskId);
            wrong.get(1).put("targetMemberId", String.valueOf(target));
            assertRejected(send(request(ROOM, newRun(ROOM), taskId, wrong)));
        }

        assertNothingCreated();
    }

    @Test
    @DisplayName("remainingStepIds에 이 할 일의 단계가 아닌 것이 있으면 거절, 투표·메시지 없음")
    void remainingStepsMustBelongToTask() throws Exception {
        long taskId = assignedTask(ROOM, MATE);
        long anotherTaskStep = stepIds(assignedTask(ROOM, MATE)).getFirst();

        for (long stepId : new long[] {anotherTaskStep, 999_999L}) {
            List<Map<String, Object>> wrong = options(taskId);
            wrong.get(2).put("remainingStepIds",
                    List.of(String.valueOf(stepIds(taskId).getFirst()), String.valueOf(stepId)));
            assertRejected(send(request(ROOM, newRun(ROOM), taskId, wrong)));
        }

        assertNothingCreated();
    }

    @Test
    @DisplayName("범위를 줄인 결과 체크리스트가 0개면 400, 새 문구만 남겨도 1개 이상이면 성공")
    void reducedChecklistMustNotBeEmpty() throws Exception {
        long taskId = assignedTask(ROOM, MATE);
        List<Map<String, Object>> empty = options(taskId);
        empty.get(2).put("remainingStepIds", List.of());
        empty.get(2).put("newStepTexts", List.of());

        send(request(ROOM, newRun(ROOM), taskId, empty)).andExpect(status().isBadRequest());
        assertNothingCreated();

        List<Map<String, Object>> onlyNew = options(taskId);
        onlyNew.get(2).put("remainingStepIds", List.of());
        send(request(ROOM, newRun(ROOM), taskId, onlyNew)).andExpect(status().isOk());
    }

    // ---------------------------------------------------------------------------
    // 비공개 실행과 임시 어댑터
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("PRIVATE 실행의 create_reassign_vote는 403 INVALID_RUN_CAPABILITY, 투표·메시지 없음")
    void privateRunCannotCreateVote() throws Exception {
        long taskId = assignedTask(ROOM, MATE);

        assertError(send(request(ROOM, newPrivateRun(ROOM), taskId, options(taskId))),
                403, "INVALID_RUN_CAPABILITY");

        assertNothingCreated();
    }

    @Test
    @DisplayName("PRIVATE 실행의 propose_assignee는 403 INVALID_RUN_CAPABILITY, 제안·메시지 없음")
    void privateRunCannotProposeAssignee() throws Exception {
        long taskId = createTask(ROOM);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("roomId", String.valueOf(ROOM));
        body.put("runId", String.valueOf(newPrivateRun(ROOM)));
        body.put("taskId", String.valueOf(taskId));
        // 후보 두 명이 동점이면 ID가 작은 ME가 1순위다. 1순위를 제안해야 403 말고는 거절될 이유가 없다
        body.put("memberId", String.valueOf(ME));
        body.put("reason", "맡아 줄 수 있어 보입니다.");
        long events = count("task_events");

        assertError(call("propose_assignee", body), 403, "INVALID_RUN_CAPABILITY");

        assertThat(count("task_assignments")).isZero();
        assertThat(count("task_events")).isEqualTo(events);
        assertThat(count("messages")).isZero();
    }

    @Test
    @DisplayName("A 연동 전 임시 어댑터의 투표 생성은 503 DEPENDENCY_UNAVAILABLE")
    void unavailableAdapterRejects() {
        // Fake(@Primary)를 뺀 나머지가 실행 서버에 등록되는 임시 어댑터다
        List<ReassignVotePort> adapters = context.getBeansOfType(ReassignVotePort.class).values().stream()
                .filter(port -> port != votes)
                .toList();
        assertThat(adapters).hasSize(1);
        ReassignVotePort.Options options = new ReassignVotePort.Options(List.of(
                new ReassignVotePort.Option("마감 미루기", Action.POSTPONE, NEW_DUE, null, null, null),
                new ReassignVotePort.Option("담당 바꾸기", Action.HANDOVER, null, ME, null, null),
                new ReassignVotePort.Option("범위 줄이기", Action.REDUCE_SCOPE, null, null,
                        List.of(), List.of("핵심 장표만"))));

        assertThatThrownBy(() -> adapters.getFirst().open(ROOM, 1L, CLOSES, options))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE));
    }

    // ---------------------------------------------------------------------------
    // 준비·요청·단언 도우미
    // ---------------------------------------------------------------------------

    private long createTask(long roomId) {
        return creation.createManual(roomId, ME, new NewTaskCommand(TITLE, null, DUE, null,
                List.of(), 90, List.of("초안", "검토"), List.of(), null));
    }

    private long assignedTask(long roomId, long memberId) {
        long taskId = createTask(roomId);
        assignments.proposeDirect(roomId, taskId, memberId, "테스트 준비", false);
        long offerId = jdbc.queryForObject("select id from task_assignments where task_id = ?", Long.class, taskId);
        assignments.respond(roomId, taskId, offerId, memberId, true, null);
        return taskId;
    }

    private List<Long> stepIds(long taskId) {
        return jdbc.queryForList("select id from task_steps where task_id = ? order by position", Long.class, taskId);
    }

    private long newRun(long roomId) {
        return insertRun(roomId, "HOURLY", "TEAM", null, "room-" + roomId);
    }

    // 고충 처리처럼 제보자 소유의 비공개 실행
    private long newPrivateRun(long roomId) {
        return insertRun(roomId, "COMPLAINT_BATCH", "PRIVATE", ME, "complaint-" + roomId);
    }

    private long insertRun(long roomId, String trigger, String visibility, Long ownerId, String threadId) {
        return jdbc.queryForObject("insert into agent_runs (room_id, trigger_kind, trigger_key, status, visibility, "
                + "private_member_id, checkpoint_thread_id, created_at, updated_at) "
                + "values (?, ?, ?, 'RUNNING', ?, ?, ?, now(), now()) returning id",
                Long.class, roomId, trigger, UUID.randomUUID().toString(), visibility, ownerId, threadId);
    }

    // 3종 각 1개의 정상 선택지. 테스트가 일부를 바꿔 쓸 수 있게 매번 새 객체를 만든다
    private List<Map<String, Object>> options(long taskId) {
        Map<String, Object> postpone = option("마감 미루기", "POSTPONE");
        postpone.put("newDueAt", NEW_DUE.toString());
        Map<String, Object> handover = option("담당 바꾸기", "HANDOVER");
        handover.put("targetMemberId", String.valueOf(ME));
        Map<String, Object> reduce = option("범위 줄이기", "REDUCE_SCOPE");
        reduce.put("remainingStepIds", List.of(String.valueOf(stepIds(taskId).getFirst())));
        reduce.put("newStepTexts", List.of("핵심 장표만"));
        return new ArrayList<>(List.of(postpone, handover, reduce));
    }

    private Map<String, Object> option(String label, String action) {
        Map<String, Object> option = new LinkedHashMap<>();
        option.put("label", label);
        option.put("action", action);
        return option;
    }

    // openapi Operation102Request: {roomId, runId, vote: {taskId, closesAt, options}}
    private Map<String, Object> request(long roomId, long runId, long taskId, List<Map<String, Object>> options) {
        Map<String, Object> vote = new LinkedHashMap<>();
        vote.put("taskId", String.valueOf(taskId));
        vote.put("closesAt", CLOSES.toString());
        vote.put("options", options);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("roomId", String.valueOf(roomId));
        body.put("runId", String.valueOf(runId));
        body.put("vote", vote);
        return body;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> vote(Map<String, Object> body) {
        return (Map<String, Object>) body.get("vote");
    }

    private ResultActions send(Map<String, Object> body) throws Exception {
        return call("create_reassign_vote", body);
    }

    private ResultActions call(String tool, Map<String, Object> body) throws Exception {
        return mvc.perform(post("/internal/v1/tools/" + tool)
                .header("Authorization", "Bearer " + TOKEN)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    private void assertError(ResultActions result, int httpStatus, String code) throws Exception {
        result.andExpect(status().is(httpStatus)).andExpect(jsonPath("$.code").value(code));
    }

    // 값 검증 거절. 엔드포인트가 낸 오류인지 code 가 있는 것으로도 확인한다
    private void assertRejected(ResultActions result) throws Exception {
        var response = result.andReturn().getResponse();
        assertThat(response.getStatus()).isIn(400, 409);
        assertThat((String) JsonPath.read(response.getContentAsString(), "$.code")).isNotBlank();
    }

    private void assertNothingCreated() {
        assertThat(votes.calls()).isEmpty();
        assertThat(count("messages")).isZero();
    }

    private long count(String from) {
        return jdbc.queryForObject("select count(*) from " + from, Long.class);
    }
}
