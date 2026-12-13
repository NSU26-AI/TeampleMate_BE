/*
 * A093 get_member_workload와, 기간 몫 업무량이 A094 rank_assignees에 반영되는 것을 고정하는 통합 테스트
 * (이슈 #28 Task 5).
 *
 * 기준: task-5-brief, API 명세 A093("시험 주간 절반 반영"), openapi RunContext·Workload.
 * 막으려는 잘못: 먼 마감 업무가 업무량을 부풀리는 것, A093이 셀 기간을 잘못 고르는 것,
 * 끝났거나 수락하지 않은 업무가 업무량에 들어가는 것.
 *
 * 셀 기간의 끝(until)은 응답에 없으므로 AssigneeCandidatePort가 받은 값(가용 시간을 센 마지막 시각)과
 * assignedMinutes로 확인한다. "날의 끝"을 23:59:59.x로 잡든 다음 날 00:00으로 잡든 통과하게 범위로 본다.
 * 시각: NOW = 2026-12-14 09:00(Asia/Seoul).
 */
package com.teamplemate.conversation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.conversation.port.FakeMilestonePort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.task.port.AssigneeCandidatePort.AssigneeProfile;
import com.teamplemate.task.port.FakeAssigneeCandidatePort;
import com.teamplemate.task.service.TaskAssignmentService;
import com.teamplemate.task.service.TaskCreationService;
import com.teamplemate.task.service.TaskCreationService.NewTaskCommand;
import jakarta.servlet.Filter;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.DefaultMockMvcBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
@TestPropertySource(properties = "teamplemate.internal.service-token=" + WorkloadApiTest.TOKEN)
class WorkloadApiTest {

    static final String TOKEN = "test-internal-service-token";

    private static final long ROOM = 1L;
    private static final long OTHER_ROOM = 2L;
    private static final long ME = 10L;
    private static final long MATE = 11L;
    private static final long THIRD = 12L;
    private static final long RUN = 500L;
    private static final long OTHER_ROOM_RUN = 501L;
    private static final long PAST_MILESTONE = 700L;
    private static final long NEAR_MILESTONE = 701L;
    private static final long LATER_MILESTONE = 702L;
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");

    private final JsonMapper json = new JsonMapper();
    private final MockMvc mvc;
    private final JdbcTemplate jdbc;
    private final TaskCreationService creation;
    private final TaskAssignmentService assignments;
    private final FakeRoomClockPort clock;
    private final FakeAssigneeCandidatePort candidates;
    private final FakeMilestonePort milestones;

    @Autowired
    WorkloadApiTest(WebApplicationContext context, JdbcTemplate jdbc, TaskCreationService creation,
            TaskAssignmentService assignments, FakeRoomClockPort clock, FakeAssigneeCandidatePort candidates,
            FakeMilestonePort milestones) {
        this.mvc = mockMvcWithFilters(context);
        this.jdbc = jdbc;
        this.creation = creation;
        this.assignments = assignments;
        this.clock = clock;
        this.candidates = candidates;
        this.milestones = milestones;
    }

    // 실행 서버처럼 서비스 토큰 필터를 거치는 MockMvc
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
        clock.clear();
        candidates.clear();
        milestones.clear();
        for (long roomId : new long[] {ROOM, OTHER_ROOM}) {
            clock.setRoomNow(roomId, NOW);
            clock.setRoomZone(roomId, SEOUL);
        }
        // MATE만 시험 주간이고 가용 601분(절반은 버림해서 300분)
        candidates.setProfiles(ROOM, List.of(
                new AssigneeProfile(ME, Set.of(), 300, false),
                new AssigneeProfile(MATE, Set.of("ppt"), 601, true),
                new AssigneeProfile(THIRD, Set.of("ppt"), 300, false)));
        candidates.setProfiles(OTHER_ROOM, List.of(new AssigneeProfile(ME, Set.of(), 300, false)));
    }

    // ---------------------------------------------------------------------------
    // A093 응답 모양과 시험 주간
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("A093은 할 일이 0건이어도 200이고 후보마다 네 필드를 배열로 돌려준다")
    void emptyRoomReturnsEveryCandidate() throws Exception {
        String body = call(context(ROOM))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3))
                .andReturn().getResponse().getContentAsString();

        List<Map<String, Object>> rows = JsonPath.read(body, "$");
        assertThat(rows).allSatisfy(row -> assertThat(row)
                .containsOnlyKeys("memberId", "availableMinutes", "assignedMinutes", "examAdjusted"));
        assertThat(JsonPath.<List<String>>read(body, "$[*].memberId")).containsExactlyInAnyOrder("10", "11", "12");
        assertThat(assigned(body)).containsValues(0, 0, 0).hasSize(3);
    }

    @Test
    @DisplayName("A093은 시험 주간이면 가용 시간을 절반(버림)으로 하고 examAdjusted=true")
    void examWeekHalvesAvailableMinutes() throws Exception {
        String body = call(context(ROOM))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(row(body, MATE)).containsEntry("availableMinutes", 300).containsEntry("examAdjusted", true);
        assertThat(row(body, ME)).containsEntry("availableMinutes", 300).containsEntry("examAdjusted", false);
        assertThat(row(body, THIRD)).containsEntry("availableMinutes", 300).containsEntry("examAdjusted", false);
    }

    @Test
    @DisplayName("A093은 방에 후보가 없으면 빈 배열")
    void noCandidates() throws Exception {
        candidates.setProfiles(ROOM, List.of());

        call(context(ROOM))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }

    // ---------------------------------------------------------------------------
    // A093 셀 기간(until)
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("A093 기간 1: 열린 할 일의 마일스톤 중 오늘 이후 가장 가까운 날의 끝까지 센다")
    void windowEndsAtNearestUpcomingMilestone() throws Exception {
        milestones.setDueOn(ROOM, PAST_MILESTONE, LocalDate.of(2026, 12, 10));
        milestones.setDueOn(ROOM, NEAR_MILESTONE, LocalDate.of(2026, 12, 17));
        milestones.setDueOn(ROOM, LATER_MILESTONE, LocalDate.of(2026, 12, 24));
        // 지난 마일스톤의 업무(밀린 일)와 더 늦은 마일스톤의 업무. 담당자가 없어 업무량에는 들어가지 않는다
        createTask(ROOM, days(-4), PAST_MILESTONE, 60);
        createTask(ROOM, days(10), LATER_MILESTONE, 60);
        createTask(ROOM, days(3), NEAR_MILESTONE, 60);
        // MATE의 먼 마감 업무: 30일 동안 7200분
        accept(createTask(ROOM, days(30), null, 7200), MATE);

        String body = call(context(ROOM))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        Instant until = lastUntil();
        assertEndOfSeoulDay(until, LocalDate.of(2026, 12, 17));
        // 12-17 자정(서울)까지는 87시간: ceil(7200 * 87 / 720) = 870
        assertThat(assigned(body).get(String.valueOf(MATE))).isEqualTo(870);
    }

    @Test
    @DisplayName("A093 기간 1: 끝난 할 일의 마일스톤은 고르지 않는다")
    void closedTaskMilestoneIsIgnored() throws Exception {
        milestones.setDueOn(ROOM, NEAR_MILESTONE, LocalDate.of(2026, 12, 15));
        milestones.setDueOn(ROOM, LATER_MILESTONE, LocalDate.of(2026, 12, 18));
        long done = createTask(ROOM, days(1), NEAR_MILESTONE, 60);
        jdbc.update("update tasks set status = 'DONE' where id = ?", done);
        createTask(ROOM, days(3), LATER_MILESTONE, 60);

        call(context(ROOM)).andExpect(status().isOk());

        assertEndOfSeoulDay(lastUntil(), LocalDate.of(2026, 12, 18));
    }

    @Test
    @DisplayName("A093 기간 1: 오늘은 UTC가 아니라 방 timezone 날짜로 정한다")
    void todayIsRoomLocalDate() throws Exception {
        // UTC로는 12-14 16:00이지만 서울은 이미 12-15 01:00이라 12-14 마일스톤은 지난 날이다
        clock.setRoomNow(ROOM, Instant.parse("2026-12-14T16:00:00Z"));
        milestones.setDueOn(ROOM, PAST_MILESTONE, LocalDate.of(2026, 12, 14));
        milestones.setDueOn(ROOM, NEAR_MILESTONE, LocalDate.of(2026, 12, 18));
        createTask(ROOM, days(3), PAST_MILESTONE, 60);
        createTask(ROOM, days(3), NEAR_MILESTONE, 60);

        call(context(ROOM)).andExpect(status().isOk());

        assertEndOfSeoulDay(lastUntil(), LocalDate.of(2026, 12, 18));
    }

    @Test
    @DisplayName("A093 기간 2: 오늘 이후 마일스톤이 없으면 가장 늦은 열린 마감까지 센다")
    void windowFallsBackToLatestOpenDue() throws Exception {
        milestones.setDueOn(ROOM, PAST_MILESTONE, LocalDate.of(2026, 12, 10));
        createTask(ROOM, days(3), PAST_MILESTONE, 60);
        accept(createTask(ROOM, days(20), null, 100), MATE);
        accept(createTask(ROOM, days(5), null, 300), MATE);
        // 더 늦지만 끝난 업무는 기간을 늘리지 않는다
        long cancelled = createTask(ROOM, days(40), null, 60);
        jdbc.update("update tasks set status = 'CANCELLED' where id = ?", cancelled);

        String body = call(context(ROOM))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(lastUntil()).isEqualTo(days(20));
        // 모두 기간 안 마감이라 전부 센다
        assertThat(assigned(body).get(String.valueOf(MATE))).isEqualTo(400);
    }

    @Test
    @DisplayName("A093 기간 3: 열린 할 일이 없으면 지금부터 7일")
    void windowDefaultsToSevenDaysWithoutTasks() throws Exception {
        call(context(ROOM)).andExpect(status().isOk());

        assertThat(lastUntil()).isEqualTo(days(7));
    }

    @Test
    @DisplayName("A093 기간 3: 열린 마감이 모두 지났으면 지금부터 7일이고 밀린 일은 전부 센다")
    void windowDefaultsToSevenDaysWhenAllOverdue() throws Exception {
        accept(createTask(ROOM, days(-3), null, 500), MATE);
        accept(createTask(ROOM, days(-1), null, 70), MATE);

        String body = call(context(ROOM))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(lastUntil()).isEqualTo(days(7));
        assertThat(assigned(body).get(String.valueOf(MATE))).isEqualTo(570);
    }

    // ---------------------------------------------------------------------------
    // A093 업무량에 넣는 업무
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("A093 assignedMinutes는 수락한 열린 업무의 진행률을 뺀 기간 몫 합이다")
    void assignedMinutesSumsOnlyAcceptedOpenTasks() throws Exception {
        // 마일스톤이 없어 기간 끝은 가장 늦은 열린 마감(10일 뒤)
        long halfDone = createTask(ROOM, days(5), null, 300);
        accept(halfDone, MATE);
        completeFirstStep(halfDone);
        accept(createTask(ROOM, days(10), null, 200), MATE);
        // 아래는 모두 넣지 않는다: 수락 전 제안, 담당 없음, 완료, 취소, 비활성
        assignments.proposeDirect(ROOM, createTask(ROOM, days(5), null, 1000), MATE, "테스트 준비", false);
        createTask(ROOM, days(5), null, 1000);
        for (String change : List.of("status = 'DONE'", "status = 'CANCELLED'", "is_active = false")) {
            long excluded = createTask(ROOM, days(5), null, 1000);
            accept(excluded, MATE);
            jdbc.update("update tasks set " + change + " where id = ?", excluded);
        }

        String body = call(context(ROOM))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(assigned(body)).containsEntry(String.valueOf(MATE), 350)
                .containsEntry(String.valueOf(ME), 0)
                .containsEntry(String.valueOf(THIRD), 0);
    }

    @Test
    @DisplayName("A093은 다른 방의 업무를 세지 않고 다른 방의 마감으로 기간을 정하지 않는다")
    void otherRoomIsIsolated() throws Exception {
        accept(createTask(ROOM, days(20), null, 400), ME);

        String body = call(context(OTHER_ROOM))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andReturn().getResponse().getContentAsString();

        assertThat(assigned(body)).containsEntry(String.valueOf(ME), 0);
        assertThat(candidates.calls().get(candidates.calls().size() - 1).roomId()).isEqualTo(OTHER_ROOM);
        assertThat(lastUntil()).isEqualTo(days(7));
    }

    // ---------------------------------------------------------------------------
    // A093 거절 경로와 실행 기록
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("A093은 서비스 토큰이 없거나 틀리면 401")
    void wrongTokenRejected() throws Exception {
        for (String authorization : List.of("", "Bearer wrong-token")) {
            mvc.perform(request(context(ROOM), authorization, UUID.randomUUID().toString()))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        }
    }

    @Test
    @DisplayName("A093은 Idempotency-Key가 없으면 400")
    void idempotencyKeyRequired() throws Exception {
        mvc.perform(request(context(ROOM), "Bearer " + TOKEN, null))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    @DisplayName("A093은 RunContext에 없는 필드(LLM이 낸 숫자 포함)가 있거나 runId가 없으면 400")
    void unknownFieldRejected() throws Exception {
        Map<String, Object> extra = context(ROOM);
        extra.put("availableMinutes", 999);
        Map<String, Object> missing = context(ROOM);
        missing.remove("runId");

        for (Map<String, Object> body : List.of(extra, missing)) {
            call(body).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        }
    }

    @Test
    @DisplayName("A093은 다른 방의 실행 ID로 부르면 403 INVALID_RUN_CAPABILITY")
    void runOfAnotherRoomRejected() throws Exception {
        Map<String, Object> body = context(ROOM);
        body.put("runId", String.valueOf(OTHER_ROOM_RUN));

        call(body).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("INVALID_RUN_CAPABILITY"));
    }

    @Test
    @DisplayName("A093 호출은 get_member_workload 조회 step 1건으로 남는다")
    void callIsRecordedAsReadStep() throws Exception {
        call(context(ROOM)).andExpect(status().isOk());

        assertThat(jdbc.queryForList("select tool_name, is_write from agent_steps where run_id = ?", RUN))
                .singleElement()
                .satisfies(step -> assertThat(step)
                        .containsEntry("tool_name", "get_member_workload")
                        .containsEntry("is_write", false));
    }

    // ---------------------------------------------------------------------------
    // A094 rank_assignees: 업무량은 대상 할 일 마감까지의 몫
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("A094는 먼 마감 업무만 가진 팀원을 기간 몫으로 계산해 1위로 둔다(assign-v2)")
    void farDueWorkloadDoesNotPushMemberDown() throws Exception {
        candidates.setProfiles(ROOM, List.of(
                new AssigneeProfile(MATE, Set.of("ppt"), 600, false),
                new AssigneeProfile(THIRD, Set.of("ppt"), 300, false)));
        // MATE: 60일 뒤 마감 1200분. 통째로 세면 -5점(2위), 대상 마감(6일)까지의 몫만 세면 1위
        accept(createTask(ROOM, days(60), null, 1200), MATE);
        long target = createTask(ROOM, days(6), null, 90);

        String body = rank(target)
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(JsonPath.<List<String>>read(body, "$[*].memberId")).containsExactly("11", "12");
        assertThat(JsonPath.<String>read(body, "$[0].ruleVersion")).isEqualTo("assign-v2");
        // 1200 * 6 / 60 = 120분. 점수 = 5 + 10 - 2 = 13
        assertThat(JsonPath.<Number>read(body, "$[0].factors.assignedMinutes").intValue()).isEqualTo(120);
        assertThat(JsonPath.<Number>read(body, "$[0].score").doubleValue()).isEqualTo(13.0);
        assertThat(lastUntil()).isEqualTo(days(6));
    }

    @Test
    @DisplayName("A094 업무량은 마일스톤이 아니라 대상 마감까지 세고 진행률만큼 뺀다")
    void rankUsesTargetDueAndProgress() throws Exception {
        milestones.setDueOn(ROOM, NEAR_MILESTONE, LocalDate.of(2026, 12, 15));
        long held = createTask(ROOM, days(4), NEAR_MILESTONE, 200);
        accept(held, MATE);
        completeFirstStep(held);
        long target = createTask(ROOM, days(6), null, 90);

        String body = rank(target)
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        List<Number> mate = JsonPath.read(body, "$[?(@.memberId == '11')].factors.assignedMinutes");
        assertThat(mate).containsExactly(100);
    }

    @Test
    @DisplayName("A094 대상 마감이 지났으면 지금부터 7일로 세어, 밀린 일이 많은 팀원이 뒤로 간다")
    void overdueTargetUsesSevenDayWindow() throws Exception {
        long target = prepareOverdueTarget();

        String body = rank(target)
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(JsonPath.<List<String>>read(body, "$[*].memberId")).containsExactly("12", "11");
        // 밀린 900분 + 7일 안 마감 300분
        assertThat(JsonPath.<Number>read(body, "$[1].factors.assignedMinutes").intValue()).isEqualTo(1200);
        assertThat(lastUntil()).isEqualTo(days(7));
    }

    @Test
    @DisplayName("직접 지정 제안도 대상 마감이 지났으면 같은 7일 창을 쓴다")
    void overdueTargetDirectProposalUsesSameWindow() throws Exception {
        long target = prepareOverdueTarget();
        candidates.calls().clear();

        var offer = assignments.proposeDirect(ROOM, target, MATE, "테스트 준비", false);

        assertThat(lastUntil()).isEqualTo(days(7));
        assertThat(jdbc.queryForObject("select score_snapshot ->> 'assignedMinutes' from task_assignments "
                + "where id = ?", String.class, Long.parseLong(offer.id()))).isEqualTo("1200");
    }

    // 대상은 3일 전 마감. MATE는 대상보다 늦게 밀린 업무(1일 전)와 3일 뒤 마감 업무를 갖는다
    private long prepareOverdueTarget() {
        candidates.setProfiles(ROOM, List.of(
                new AssigneeProfile(MATE, Set.of("ppt"), 600, false),
                new AssigneeProfile(THIRD, Set.of("ppt"), 300, false)));
        accept(createTask(ROOM, days(-1), null, 900), MATE);
        accept(createTask(ROOM, days(3), null, 300), MATE);
        return createTask(ROOM, days(-3), null, 90);
    }

    // ---------------------------------------------------------------------------
    // 준비용 도우미
    // ---------------------------------------------------------------------------

    private void seedRun(long id, long roomId) {
        jdbc.update("insert into agent_runs (id, room_id, trigger_kind, trigger_key, status, visibility, "
                        + "checkpoint_thread_id, created_at, updated_at) overriding system value "
                        + "values (?, ?, 'HOURLY', ?, 'QUEUED', 'TEAM', ?, now(), now())",
                id, roomId, "seed-" + id, "room-" + roomId);
    }

    private static Instant days(int days) {
        return NOW.plus(Duration.ofDays(days));
    }

    // 요구 스킬 ppt, 체크리스트 2개(하나를 끝내면 진행률 50%)
    private long createTask(long roomId, Instant dueAt, Long milestoneId, int estimatedMinutes) {
        return creation.createManual(roomId, ME, new NewTaskCommand("발표 자료 만들기", null, dueAt, milestoneId,
                List.of("ppt"), estimatedMinutes, List.of("목차 잡기", "초안"), List.of(), null));
    }

    private void completeFirstStep(long taskId) {
        jdbc.update("update task_steps set completed_at = now(), completed_by_member_id = ? "
                + "where task_id = ? and position = 0", MATE, taskId);
    }

    private void accept(long taskId, long memberId) {
        assignments.proposeDirect(ROOM, taskId, memberId, "테스트 준비", false);
        long offerId = jdbc.queryForObject(
                "select id from task_assignments where task_id = ? and status = 'PROPOSED'", Long.class, taskId);
        assignments.respond(ROOM, taskId, offerId, memberId, true, null);
        // 준비 과정에서 남은 후보 조회 기록을 지워, 검증할 때 도구 호출의 것만 보이게 한다
        candidates.calls().clear();
    }

    private static Map<String, Object> context(long roomId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("runId", String.valueOf(roomId == OTHER_ROOM ? OTHER_ROOM_RUN : RUN));
        body.put("roomId", String.valueOf(roomId));
        return body;
    }

    private MockHttpServletRequestBuilder request(Map<String, Object> body, String authorization, String key)
            throws Exception {
        MockHttpServletRequestBuilder request = post("/internal/v1/tools/get_member_workload")
                .header("Authorization", authorization)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body));
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        return request;
    }

    private ResultActions call(Map<String, Object> body) throws Exception {
        return mvc.perform(request(body, "Bearer " + TOKEN, UUID.randomUUID().toString()));
    }

    private ResultActions rank(long taskId) throws Exception {
        candidates.calls().clear();
        Map<String, Object> body = context(ROOM);
        body.put("taskId", String.valueOf(taskId));
        return mvc.perform(post("/internal/v1/tools/rank_assignees")
                .header("Authorization", "Bearer " + TOKEN)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    // 마지막 도구 호출이 가용 시간을 센 끝 시각
    private Instant lastUntil() {
        assertThat(candidates.calls()).isNotEmpty();
        return candidates.calls().get(candidates.calls().size() - 1).until();
    }

    private static void assertEndOfSeoulDay(Instant until, LocalDate day) {
        Instant nextMidnight = day.plusDays(1).atStartOfDay(SEOUL).toInstant();
        assertThat(until).isBetween(nextMidnight.minusSeconds(60), nextMidnight);
    }

    private static Map<String, Object> row(String body, long memberId) {
        List<Map<String, Object>> rows = JsonPath.read(body, "$[?(@.memberId == '" + memberId + "')]");
        assertThat(rows).hasSize(1);
        return rows.get(0);
    }

    // memberId(문자열) -> assignedMinutes. 응답 순서는 정해진 바가 없어 순서를 보지 않는다
    private static Map<String, Integer> assigned(String body) {
        List<Map<String, Object>> rows = JsonPath.read(body, "$");
        return rows.stream().collect(Collectors.toMap(row -> (String) row.get("memberId"),
                row -> ((Number) row.get("assignedMinutes")).intValue()));
    }
}
