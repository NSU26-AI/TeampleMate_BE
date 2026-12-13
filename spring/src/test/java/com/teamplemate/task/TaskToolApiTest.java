/*
 * 내부 도구 API의 수용 기준을 고정하는 통합 테스트(이슈 #26 작업 6).
 * 대상: A091 list_risky_tasks, A092 get_task_detail, A094 rank_assignees, A101 propose_assignee와
 *       /internal/v1/* 의 서비스 토큰 필터.
 * 기준: task-6-brief Step 1, 설계 2026-12-14-task-assignment-design.md 5·7절, API 명세 A091~A101,
 *       openapi RunContext·RiskyTask·RankedAssignee·Operation92/94/101Request.
 *
 * 요청 모양은 AI 서버(ai/app/tools/client.py)와 같다. 토큰은 Authorization: Bearer, 키는 Idempotency-Key,
 * 본문은 도구 인자 + runId + roomId 이다.
 * 에이전트는 방 구성원이 아니므로 CurrentMemberPort 에 아무도 로그인시키지 않는다.
 * 할 일 준비는 HTTP 대신 서비스 빈으로 한다.
 *
 * 도구는 방에 속한 실행(agent_runs)의 runId로만 부를 수 있어(이슈 #28, API 명세 6절) 방마다 실행 하나를 SQL로 넣는다.
 * 한 실행에는 도구 8회·쓰기 3회 한도가 있으므로 테스트 하나가 그 안에서 호출해야 한다(한도는 ToolBudgetTest).
 *
 * 준비한 후보(업무의 요구 스킬은 ppt, 점수 = 일치 스킬 * 5 + 가용 시간 - 업무량):
 *   MATE  ppt, 600분 = 15점 (1위)
 *   THIRD ppt, 300분 = 10점 (2위)
 *   ME    없음, 300분 = 5점  (3위)
 */
package com.teamplemate.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.conversation.port.FakeMilestonePort;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.task.port.AssigneeCandidatePort.AssigneeProfile;
import com.teamplemate.task.port.FakeAssigneeCandidatePort;
import com.teamplemate.task.service.TaskAssignmentService;
import com.teamplemate.task.service.TaskCreationService;
import com.teamplemate.task.service.TaskCreationService.NewTaskCommand;
import jakarta.servlet.Filter;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
// 중첩 클래스가 빈 값으로 덮어쓸 수 있도록 @SpringBootTest(properties)가 아니라 @TestPropertySource를 쓴다
@TestPropertySource(properties = "teamplemate.internal.service-token=" + TaskToolApiTest.TOKEN)
class TaskToolApiTest {

    static final String TOKEN = "test-internal-service-token";

    private static final long ROOM = 1L;
    private static final long OTHER_ROOM = 2L;
    private static final long ME = 10L;
    private static final long MATE = 11L;
    private static final long THIRD = 12L;
    private static final long RUN = 500L;
    private static final long OTHER_ROOM_RUN = 501L;
    private static final long MILESTONE = 700L;
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");
    /** 마감이 지난 시각. */
    private static final Instant PAST = Instant.parse("2026-12-13T09:00:00Z");
    /** 48시간 이내. */
    private static final Instant SOON = Instant.parse("2026-12-15T00:00:00Z");
    /** 48시간보다 뒤. */
    private static final Instant FAR = Instant.parse("2026-12-20T09:00:00Z");

    private final JsonMapper json = new JsonMapper();
    private final MockMvc mvc;
    private final JdbcTemplate jdbc;
    private final TaskCreationService creation;
    private final TaskAssignmentService assignments;
    private final FakeCurrentMemberPort currentMember;
    private final FakeRoomClockPort clock;
    private final FakeAssigneeCandidatePort candidates;
    private final FakeMilestonePort milestones;

    @Autowired
    TaskToolApiTest(WebApplicationContext context, JdbcTemplate jdbc, TaskCreationService creation,
            TaskAssignmentService assignments, FakeCurrentMemberPort currentMember, FakeRoomClockPort clock,
            FakeAssigneeCandidatePort candidates, FakeMilestonePort milestones) {
        this.mvc = mockMvcWithFilters(context);
        this.jdbc = jdbc;
        this.creation = creation;
        this.assignments = assignments;
        this.currentMember = currentMember;
        this.clock = clock;
        this.candidates = candidates;
        this.milestones = milestones;
    }

    /**
     * 실행 서버처럼 등록된 필터를 거치는 MockMvc를 만든다.
     * 필터를 @Component 빈으로 두든 FilterRegistrationBean(URL 패턴)으로 두든 같은 범위로 적용된다.
     */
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
        seedRun(RUN, ROOM);
        seedRun(OTHER_ROOM_RUN, OTHER_ROOM);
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
                new AssigneeProfile(MATE, Set.of("ppt"), 600, false),
                new AssigneeProfile(THIRD, Set.of("ppt"), 300, false)));
    }

    // ---------------------------------------------------------------------------
    // 서비스 토큰
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("토큰이 없거나 틀리면 401이고 도구가 실행되지 않는다")
    void missingOrWrongTokenRejected() throws Exception {
        long taskId = createTask(ROOM, FAR);
        Map<String, Map<String, Object>> tools = new LinkedHashMap<>();
        tools.put("list_risky_tasks", context(ROOM));
        tools.put("get_task_detail", taskBody(ROOM, taskId));
        tools.put("rank_assignees", taskBody(ROOM, taskId));
        tools.put("propose_assignee", proposal(ROOM, taskId, MATE));

        List<String> wrong = new ArrayList<>();
        wrong.add(null); // 헤더 없음
        wrong.add("Bearer wrong-token");
        wrong.add("Bearer " + TOKEN + "x");
        wrong.add("Bearer " + TOKEN.substring(0, TOKEN.length() - 1));
        wrong.add("Bearer ");
        wrong.add(TOKEN);
        wrong.add("Basic " + TOKEN);

        for (var tool : tools.entrySet()) {
            for (String authorization : wrong) {
                MockHttpServletRequestBuilder request = post("/internal/v1/tools/{name}", tool.getKey())
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(tool.getValue()));
                if (authorization != null) {
                    request.header("Authorization", authorization);
                }
                String body = mvc.perform(request)
                        .andExpect(status().isUnauthorized())
                        .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"))
                        .andReturn().getResponse().getContentAsString();
                // 공통 오류 본문
                assertThat(JsonPath.<Map<String, Object>>read(body, "$"))
                        .containsOnlyKeys("code", "message", "requestId", "fieldErrors");
                assertThat(body).doesNotContain(TOKEN);
            }
        }
        assertThat(count("task_assignments")).isZero();
    }

    @Test
    @DisplayName("서비스 토큰 필터는 /internal/v1에만 적용되고 외부 API에는 영향이 없다")
    void filterDoesNotTouchExternalApi() throws Exception {
        currentMember.signIn(ROOM, ME, false);

        mvc.perform(get("/api/v1/rooms/{r}/tasks", ROOM))
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("네 도구 모두 Idempotency-Key가 없거나 공백이면 400이고 실행되지 않는다")
    void idempotencyKeyRequired() throws Exception {
        long taskId = createTask(ROOM, FAR);
        Map<String, Map<String, Object>> tools = new LinkedHashMap<>();
        tools.put("list_risky_tasks", context(ROOM));
        tools.put("get_task_detail", taskBody(ROOM, taskId));
        tools.put("rank_assignees", taskBody(ROOM, taskId));
        tools.put("propose_assignee", proposal(ROOM, taskId, MATE));

        for (var tool : tools.entrySet()) {
            for (String key : new String[] {null, "  "}) {
                MockHttpServletRequestBuilder request = post("/internal/v1/tools/{name}", tool.getKey())
                        .header("Authorization", "Bearer " + TOKEN)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(tool.getValue()));
                if (key != null) {
                    request.header("Idempotency-Key", key);
                }
                mvc.perform(request)
                        .andExpect(status().isBadRequest())
                        .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
            }
        }
        assertThat(count("task_assignments")).isZero();
    }

    @Test
    @DisplayName("runId·roomId가 없거나 형식이 틀리거나 정의하지 않은 필드가 있으면 400")
    void invalidRunContextRejected() throws Exception {
        List<Map<String, Object>> invalid = List.of(
                Map.of("roomId", "1"),
                Map.of("runId", "500"),
                Map.of("runId", "abc", "roomId", "1"),
                Map.of("runId", "500", "roomId", "0"),
                Map.of("runId", "500", "roomId", "1", "memberId", "10"));

        for (Map<String, Object> body : invalid) {
            assertInvalid(call("list_risky_tasks", body));
        }
        assertInvalid(call("get_task_detail", context(ROOM)));
        assertInvalid(call("rank_assignees", context(ROOM)));
    }

    /** 서버에 토큰 설정이 없는 경우. 설정을 빠뜨린 서버가 열린 채로 뜨면 안 된다. */
    @Nested
    @TestPropertySource(properties = "teamplemate.internal.service-token=")
    class EmptyTokenConfigured {

        private final MockMvc unconfigured;

        @Autowired
        EmptyTokenConfigured(WebApplicationContext context) {
            this.unconfigured = mockMvcWithFilters(context);
        }

        @Test
        @DisplayName("토큰 설정이 비어 있으면 빈 Bearer도 401")
        void emptyConfigurationRejectsEverything() throws Exception {
            for (String authorization : List.of("Bearer ", "Bearer", "", "Bearer " + TOKEN)) {
                unconfigured.perform(post("/internal/v1/tools/list_risky_tasks")
                                .header("Authorization", authorization)
                                .header("Idempotency-Key", UUID.randomUUID().toString())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(json.writeValueAsString(context(ROOM))))
                        .andExpect(status().isUnauthorized())
                        .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
            }
        }
    }

    // ---------------------------------------------------------------------------
    // A091 list_risky_tasks
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("list_risky_tasks는 마감 지난 업무를 100점으로, 완료 업무는 제외")
    void overdueIsScoredAndClosedExcluded() throws Exception {
        long overdue = createTask(ROOM, PAST);
        long done = createTask(ROOM, PAST);
        long cancelled = createTask(ROOM, PAST);
        long inactive = createTask(ROOM, PAST);
        createTask(ROOM, FAR);
        jdbc.update("update tasks set status = 'DONE' where id = ?", done);
        jdbc.update("update tasks set status = 'CANCELLED' where id = ?", cancelled);
        jdbc.update("update tasks set is_active = false where id = ?", inactive);

        String body = call("list_risky_tasks", context(ROOM))
                .andExpect(status().isOk())
                // 응답은 봉투 없는 배열이다
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].taskId").value(String.valueOf(overdue)))
                .andExpect(jsonPath("$[0].riskScore").value(100))
                .andExpect(jsonPath("$[0].reasons[0]").value("마감 지남"))
                .andExpect(jsonPath("$[0].assigneeMemberId").value((Object) null))
                .andExpect(jsonPath("$[0].dueAt").value(PAST.toString()))
                .andReturn().getResponse().getContentAsString();

        assertThat(JsonPath.<Map<String, Object>>read(body, "$[0]"))
                .containsOnlyKeys("taskId", "riskScore", "reasons", "assigneeMemberId", "dueAt");
    }

    @Test
    @DisplayName("list_risky_tasks는 위험한 업무만 점수 내림차순, 같은 점수는 taskId 오름차순으로 돌려준다")
    void riskyTasksAreSorted() throws Exception {
        long soon = createTask(ROOM, SOON);
        long firstOverdue = createTask(ROOM, PAST);
        long secondOverdue = createTask(ROOM, PAST);
        createTask(ROOM, FAR);
        // 마감이 가까워도 진행률이 50% 이상이면 위험하지 않다
        long halfDone = createTask(ROOM, SOON);
        jdbc.update("update task_steps set completed_at = now(), completed_by_member_id = ? "
                + "where task_id = ? and position = 0", MATE, halfDone);
        accept(firstOverdue, MATE);

        String body = call("list_risky_tasks", context(ROOM))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(JsonPath.<List<String>>read(body, "$[*].taskId"))
                .containsExactly(String.valueOf(firstOverdue), String.valueOf(secondOverdue), String.valueOf(soon));
        assertThat(JsonPath.<List<Number>>read(body, "$[*].riskScore")).extracting(Number::intValue)
                .containsExactly(100, 100, 70);
        assertThat(JsonPath.<String>read(body, "$[0].assigneeMemberId")).isEqualTo("11");
    }

    @Test
    @DisplayName("list_risky_tasks는 마일스톤이 72시간 이내인 위험 업무에 20점을 더하고, 마일스톤만으로는 넣지 않는다")
    void milestoneAddsScoreOnlyToRiskyTasks() throws Exception {
        long plain = createTask(ROOM, SOON);
        long withMilestone = createTask(ROOM, SOON, MILESTONE);
        createTask(ROOM, FAR, MILESTONE);
        milestones.setDueOn(ROOM, MILESTONE, LocalDate.of(2026, 12, 15));

        String body = call("list_risky_tasks", context(ROOM))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andReturn().getResponse().getContentAsString();

        assertThat(JsonPath.<List<String>>read(body, "$[*].taskId"))
                .containsExactly(String.valueOf(withMilestone), String.valueOf(plain));
        assertThat(JsonPath.<List<Number>>read(body, "$[*].riskScore")).extracting(Number::intValue)
                .containsExactly(90, 70);
        assertThat(JsonPath.<List<String>>read(body, "$[0].reasons")).contains("마일스톤 72시간 이내");
    }

    @Test
    @DisplayName("list_risky_tasks는 요청한 방의 업무만 돌려준다")
    void riskyTasksAreIsolatedByRoom() throws Exception {
        long mine = createTask(ROOM, PAST);
        long theirs = createTask(OTHER_ROOM, PAST);

        String first = call("list_risky_tasks", context(ROOM))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String second = call("list_risky_tasks", context(OTHER_ROOM))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(JsonPath.<List<String>>read(first, "$[*].taskId")).containsExactly(String.valueOf(mine));
        assertThat(JsonPath.<List<String>>read(second, "$[*].taskId")).containsExactly(String.valueOf(theirs));
    }

    // ---------------------------------------------------------------------------
    // A092 get_task_detail
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("get_task_detail은 같은 방 업무를 openapi Task 모양으로 돌려준다")
    void taskDetail() throws Exception {
        long taskId = createTask(ROOM, FAR);

        String body = call("get_task_detail", taskBody(ROOM, taskId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(String.valueOf(taskId)))
                .andExpect(jsonPath("$.roomId").value("1"))
                .andExpect(jsonPath("$.title").value("발표 자료 만들기"))
                .andExpect(jsonPath("$.status").value("TODO"))
                .andExpect(jsonPath("$.progressPercent").value(0))
                .andExpect(jsonPath("$.steps.length()").value(2))
                .andReturn().getResponse().getContentAsString();

        assertThat(JsonPath.<Map<String, Object>>read(body, "$")).containsOnlyKeys("id", "roomId", "title",
                "description", "dueAt", "status", "overdue", "version", "assigneeMemberId", "progressPercent",
                "steps", "rubricItemIds", "milestoneId", "estimatedMinutes", "requiredSkills");
    }

    @Test
    @DisplayName("get_task_detail은 다른 방 업무를 404")
    void taskOfAnotherRoomNotFound() throws Exception {
        long taskId = createTask(ROOM, FAR);

        assertNotFound(call("get_task_detail", taskBody(OTHER_ROOM, taskId)));
        assertNotFound(call("get_task_detail", taskBody(ROOM, 999)));
    }

    // ---------------------------------------------------------------------------
    // A094 rank_assignees
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("rank_assignees는 memberId, score, ruleVersion, factors를 돌려준다")
    void rankAssignees() throws Exception {
        long taskId = createTask(ROOM, FAR);

        String body = call("rank_assignees", taskBody(ROOM, taskId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3))
                .andReturn().getResponse().getContentAsString();

        assertThat(JsonPath.<List<String>>read(body, "$[*].memberId")).containsExactly("11", "12", "10");
        assertThat(JsonPath.<List<Number>>read(body, "$[*].score")).extracting(Number::doubleValue)
                .containsExactly(15.0, 10.0, 5.0);
        assertThat(JsonPath.<Map<String, Object>>read(body, "$[0]"))
                .containsOnlyKeys("memberId", "score", "ruleVersion", "factors")
                .containsEntry("ruleVersion", "assign-v2");
        assertThat(JsonPath.<Map<String, Object>>read(body, "$[0].factors"))
                .containsOnlyKeys("skillMatch", "availableMinutes", "assignedMinutes");
        assertThat(List.of(
                JsonPath.<Number>read(body, "$[0].factors.skillMatch").intValue(),
                JsonPath.<Number>read(body, "$[0].factors.availableMinutes").intValue(),
                JsonPath.<Number>read(body, "$[0].factors.assignedMinutes").intValue()))
                .containsExactly(1, 600, 0);
    }

    @Test
    @DisplayName("rank_assignees는 이 업무를 거절한 후보를 빼고, 다른 방 업무는 404")
    void rankExcludesRejectedAndOtherRoom() throws Exception {
        long taskId = createTask(ROOM, FAR);
        assignments.proposeByAgent(ROOM, taskId, MATE, "에이전트 제안");
        assignments.respond(ROOM, taskId, offerId(taskId), MATE, false, null);

        String body = call("rank_assignees", taskBody(ROOM, taskId))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(JsonPath.<List<String>>read(body, "$[*].memberId")).containsExactly("12", "10");
        assertNotFound(call("rank_assignees", taskBody(OTHER_ROOM, taskId)));
    }

    // ---------------------------------------------------------------------------
    // A101 propose_assignee
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("propose_assignee 1위 → PROPOSED, 같은 요청 반복 → 409")
    void proposeTopCandidateOnce() throws Exception {
        long taskId = createTask(ROOM, FAR);
        Map<String, Object> body = proposal(ROOM, taskId, MATE);
        // AI 서버는 결과를 모를 때 같은 키, 같은 본문으로 다시 보낸다
        String key = "run-500-step-1";

        String response = call("propose_assignee", key, body)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.taskId").value(String.valueOf(taskId)))
                .andExpect(jsonPath("$.memberId").value("11"))
                .andExpect(jsonPath("$.status").value("PROPOSED"))
                .andExpect(jsonPath("$.reason").value("발표 자료 경험"))
                .andExpect(jsonPath("$.score").value(15.0))
                .andExpect(jsonPath("$.scoreRuleVersion").value("assign-v2"))
                .andReturn().getResponse().getContentAsString();
        assertThat(JsonPath.<Map<String, Object>>read(response, "$")).containsOnlyKeys("id", "taskId", "memberId",
                "status", "reason", "score", "scoreRuleVersion");

        call("propose_assignee", key, body)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE"));

        assertThat(count("task_assignments")).isEqualTo(1);
        // 제안만으로는 담당자가 생기지 않는다
        assertThat(jdbc.queryForObject("select current_assignment_id from tasks where id = ?", Long.class, taskId))
                .isNull();
    }

    @Test
    @DisplayName("propose_assignee는 서버 순위 1위가 아니면 409, 다른 방 업무는 404")
    void proposalIsRevalidatedByServer() throws Exception {
        long taskId = createTask(ROOM, FAR);

        for (long memberId : new long[] {THIRD, 99L}) {
            call("propose_assignee", proposal(ROOM, taskId, memberId))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("INVALID_STATE"));
        }
        assertNotFound(call("propose_assignee", proposal(OTHER_ROOM, taskId, MATE)));

        assertThat(count("task_assignments")).isZero();
    }

    // 담당 교체는 재배분 투표(F-11)를 거쳐야 하므로 도구로는 만들 수 없다
    @Test
    @DisplayName("propose_assignee는 담당자가 수락한 업무면 409")
    void proposalRejectedForAssignedTask() throws Exception {
        long taskId = createTask(ROOM, FAR);
        accept(taskId, MATE);

        call("propose_assignee", proposal(ROOM, taskId, THIRD))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("INVALID_STATE"));

        assertThat(count("task_assignments")).isEqualTo(1);
    }

    @Test
    @DisplayName("propose_assignee 본문의 score 필드는 400")
    void scoreFromLlmRejected() throws Exception {
        long taskId = createTask(ROOM, FAR);

        for (String field : List.of("score", "scoreRuleVersion", "volunteered")) {
            Map<String, Object> body = proposal(ROOM, taskId, MATE);
            body.put(field, 99);
            assertInvalid(call("propose_assignee", body));
        }

        assertThat(count("task_assignments")).isZero();
    }

    @Test
    @DisplayName("propose_assignee는 taskId·memberId·reason이 없거나 reason이 비면 400")
    void proposalRequiredFields() throws Exception {
        long taskId = createTask(ROOM, FAR);

        for (String field : List.of("taskId", "memberId", "reason")) {
            Map<String, Object> body = proposal(ROOM, taskId, MATE);
            body.remove(field);
            assertInvalid(call("propose_assignee", body));
        }
        Map<String, Object> empty = proposal(ROOM, taskId, MATE);
        empty.put("reason", "");
        assertInvalid(call("propose_assignee", empty));

        assertThat(count("task_assignments")).isZero();
    }

    // ---------------------------------------------------------------------------
    // 준비용 도우미
    // ---------------------------------------------------------------------------

    // 서비스 토큰만으로는 도구를 부를 수 없고, 그 방의 살아 있는(QUEUED) 실행이 있어야 한다
    private void seedRun(long id, long roomId) {
        jdbc.update("insert into agent_runs (id, room_id, trigger_kind, trigger_key, status, visibility, "
                        + "checkpoint_thread_id, created_at, updated_at) overriding system value "
                        + "values (?, ?, 'HOURLY', ?, 'QUEUED', 'TEAM', ?, now(), now())",
                id, roomId, "seed-" + id, "room-" + roomId);
    }

    private long createTask(long roomId, Instant dueAt) {
        return createTask(roomId, dueAt, null);
    }

    private long createTask(long roomId, Instant dueAt, Long milestoneId) {
        return creation.createManual(roomId, ME, new NewTaskCommand("발표 자료 만들기", null, dueAt, milestoneId,
                List.of("ppt"), 90, List.of("목차 잡기", "초안"), List.of(), null));
    }

    private void accept(long taskId, long memberId) {
        assignments.proposeDirect(ROOM, taskId, memberId, "테스트 준비", false);
        assignments.respond(ROOM, taskId, offerId(taskId), memberId, true, null);
    }

    private long offerId(long taskId) {
        return jdbc.queryForObject("select id from task_assignments where task_id = ? and status = 'PROPOSED'",
                Long.class, taskId);
    }

    private static Map<String, Object> context(long roomId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runId", String.valueOf(roomId == OTHER_ROOM ? OTHER_ROOM_RUN : RUN));
        body.put("roomId", String.valueOf(roomId));
        return body;
    }

    private static Map<String, Object> taskBody(long roomId, long taskId) {
        Map<String, Object> body = context(roomId);
        body.put("taskId", String.valueOf(taskId));
        return body;
    }

    private static Map<String, Object> proposal(long roomId, long taskId, long memberId) {
        Map<String, Object> body = taskBody(roomId, taskId);
        body.put("memberId", String.valueOf(memberId));
        body.put("reason", "발표 자료 경험");
        return body;
    }

    private ResultActions call(String tool, Map<String, Object> body) throws Exception {
        return call(tool, UUID.randomUUID().toString(), body);
    }

    private ResultActions call(String tool, String idempotencyKey, Map<String, Object> body) throws Exception {
        return mvc.perform(post("/internal/v1/tools/{name}", tool)
                .header("Authorization", "Bearer " + TOKEN)
                .header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    private int count(String table) {
        return jdbc.queryForObject("select count(*) from " + table, Integer.class);
    }

    private static void assertInvalid(ResultActions result) throws Exception {
        result.andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    private static void assertNotFound(ResultActions result) throws Exception {
        result.andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
    }
}
