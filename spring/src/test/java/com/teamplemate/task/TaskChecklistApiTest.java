/*
 * 할 일 수정과 체크리스트의 수용 기준을 고정하는 통합 테스트(이슈 #26 작업 5).
 * 대상: A059(PATCH 할 일), A061(PUT 체크리스트 구성), A062(PUT 단계 완료·취소).
 * 기준: PRD F-10, 설계 2026-12-14-task-assignment-design.md 5절, openapi TaskPatch·StepTexts·StepCheck.
 *
 * HTTP는 MockMvc, DB는 Testcontainers의 PostgreSQL을 쓰고 A 도메인 포트는 Fake로 바꿔 끼운다.
 * 할 일은 A057로 만들고, 담당자는 "제안 -> 수락" 경로로 정한다(MATE가 1위 후보다).
 * 세 API는 POST가 아니므로 Idempotency-Key를 보내지 않는다(openapi에 헤더가 없다).
 */
package com.teamplemate.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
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
import java.time.Instant;
import java.time.ZoneId;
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
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class TaskChecklistApiTest {

    private static final long ROOM = 1L;
    private static final long OTHER_ROOM = 2L;
    /** 방장이 될 수도 있는 팀원. 담당자는 아니다. */
    private static final long ME = 10L;
    private static final long MATE = 11L;
    private static final long THIRD = 12L;
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");
    private static final Instant LATER = Instant.parse("2026-12-15T03:00:00Z");
    private static final Instant DUE = Instant.parse("2026-12-20T09:00:00Z");
    private static final Instant NEW_DUE = Instant.parse("2026-12-22T09:00:00Z");

    private final JsonMapper json = new JsonMapper();
    private final MockMvc mvc;
    private final JdbcTemplate jdbc;
    private final TaskAssignmentService assignments;
    private final FakeCurrentMemberPort currentMember;
    private final FakeRoomClockPort clock;
    private final FakeAssigneeCandidatePort candidates;
    private final FakeMilestonePort milestones;

    @Autowired
    TaskChecklistApiTest(WebApplicationContext context, JdbcTemplate jdbc, TaskAssignmentService assignments,
            FakeCurrentMemberPort currentMember, FakeRoomClockPort clock, FakeAssigneeCandidatePort candidates,
            FakeMilestonePort milestones) {
        this.mvc = MockMvcBuilders.webAppContextSetup(context).build();
        this.jdbc = jdbc;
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
    // A062 단계 완료·취소
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("2단계 중 1개 완료하면 IN_PROGRESS 50, 모두 완료하면 DONE 100과 COMPLETED 이력")
    void progressFollowsCheckedSteps() throws Exception {
        long taskId = assignedTask("목차", "초안");
        List<Long> steps = stepIds(taskId);
        signInMate();

        String half = check(taskId, steps.get(0), true)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(String.valueOf(taskId)))
                .andExpect(jsonPath("$.status").value("IN_PROGRESS"))
                .andExpect(jsonPath("$.progressPercent").value(50))
                .andExpect(jsonPath("$.steps[0].completedByMemberId").value("11"))
                .andExpect(jsonPath("$.steps[1].completedAt").value((Object) null))
                .andReturn().getResponse().getContentAsString();
        // 완료 시각은 서버 시계가 아니라 방의 시각이다(F-17)
        assertThat(Instant.parse(JsonPath.read(half, "$.steps[0].completedAt"))).isEqualTo(NOW);
        assertThat(newEventKinds(taskId)).containsExactly("STEP_CHECKED");

        check(taskId, steps.get(1), true)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DONE"))
                .andExpect(jsonPath("$.progressPercent").value(100));

        assertThat(statusOf(taskId)).isEqualTo("DONE");
        assertThat(newEventKinds(taskId))
                .containsExactlyInAnyOrder("STEP_CHECKED", "STEP_CHECKED", "COMPLETED");
        assertThat(jdbc.queryForObject("select actor_member_id from task_events where kind = 'COMPLETED'",
                Long.class)).isEqualTo(MATE);
    }

    @Test
    @DisplayName("완료한 업무의 체크를 해제하면 다시 열리고 REOPENED 이력")
    void uncheckReopens() throws Exception {
        long taskId = assignedTask("목차", "초안");
        List<Long> steps = stepIds(taskId);
        signInMate();
        completeAll(taskId);
        int before = events(taskId).size();

        check(taskId, steps.get(1), false)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("IN_PROGRESS"))
                .andExpect(jsonPath("$.progressPercent").value(50))
                .andExpect(jsonPath("$.steps[1].completedAt").value((Object) null))
                .andExpect(jsonPath("$.steps[1].completedByMemberId").value((Object) null));

        assertThat(events(taskId).subList(before, events(taskId).size()))
                .containsExactlyInAnyOrder("STEP_UNCHECKED", "REOPENED");

        // DONE이 아닌 업무의 해제는 REOPENED를 남기지 않는다
        check(taskId, steps.get(0), false)
                .andExpect(jsonPath("$.status").value("TODO"))
                .andExpect(jsonPath("$.progressPercent").value(0));
        assertThat(events(taskId)).filteredOn("REOPENED"::equals).hasSize(1);
    }

    @Test
    @DisplayName("단계를 체크하면 상태가 그대로여도 version이 1씩 오르고 응답과 DB가 같다")
    void versionIncreasesByOne() throws Exception {
        long taskId = assignedTask("목차", "초안", "검토");
        List<Long> steps = stepIds(taskId);
        signInMate();

        // 1번째는 상태가 바뀌고(IN_PROGRESS), 2번째는 단계만 바뀐다
        for (long stepId : steps.subList(0, 2)) {
            int before = version(taskId);
            String body = check(taskId, stepId, true)
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();

            assertThat(JsonPath.<Integer>read(body, "$.version")).isEqualTo(before + 1);
            assertThat(version(taskId)).isEqualTo(before + 1);
        }
    }

    @Test
    @DisplayName("같은 상태로 다시 체크하면 완료자·완료 시각이 그대로이고 이력이 늘지 않는다")
    void repeatedCheckIsIgnored() throws Exception {
        long taskId = assignedTask("목차", "초안");
        List<Long> steps = stepIds(taskId);
        signInMate();
        check(taskId, steps.get(0), true).andExpect(status().isOk());
        List<String> before = events(taskId);

        // 다른 사람(방장)이 나중에 같은 요청을 보내도 처음 기록이 남아야 한다(기여 리포트의 근거)
        currentMember.signIn(ROOM, ME, true);
        clock.setRoomNow(ROOM, LATER);
        check(taskId, steps.get(0), true)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.steps[0].completedByMemberId").value("11"));
        // 체크하지 않은 단계의 해제도 바뀌는 것이 없다
        check(taskId, steps.get(1), false).andExpect(status().isOk());

        Map<String, Object> step = jdbc.queryForMap(
                "select completed_by_member_id, completed_at from task_steps where id = ?", steps.get(0));
        assertThat(step.get("completed_by_member_id")).isEqualTo(MATE);
        assertThat(((java.sql.Timestamp) step.get("completed_at")).toInstant()).isEqualTo(NOW);
        assertThat(events(taskId)).isEqualTo(before);
    }

    @Test
    @DisplayName("다른 업무의 stepId와 없는 stepId는 404이고 아무것도 바뀌지 않는다")
    void stepOfAnotherTaskNotFound() throws Exception {
        long taskId = assignedTask("목차");
        long otherTask = createTask("남의 단계");
        long foreignStep = stepIds(otherTask).get(0);
        currentMember.signIn(ROOM, ME, true);
        int version = version(taskId);

        assertNotFound(check(taskId, foreignStep, true));
        assertNotFound(check(taskId, 999, true));

        assertThat(jdbc.queryForObject("select completed_at from task_steps where id = ?", Object.class,
                foreignStep)).isNull();
        assertThat(version(taskId)).isEqualTo(version);
        assertThat(version(otherTask)).isEqualTo(1);
    }

    // ---------------------------------------------------------------------------
    // A061 체크리스트 구성 수정
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("완료한 단계의 문구를 바꾸면 그 단계의 완료가 풀리고 업무가 다시 열린다")
    void renamingCompletedStepReopens() throws Exception {
        long taskId = assignedTask("목차", "초안");
        List<Long> steps = stepIds(taskId);
        signInMate();
        completeAll(taskId);
        int before = events(taskId).size();
        int version = version(taskId);

        replace(taskId, List.of(step(steps.get(0), "목차"), step(steps.get(1), "초안 다시 쓰기")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("IN_PROGRESS"))
                .andExpect(jsonPath("$.progressPercent").value(50))
                .andExpect(jsonPath("$.version").value(version + 1))
                // 그대로 둔 단계는 ID와 완료 기록을 유지한다
                .andExpect(jsonPath("$.steps[0].id").value(String.valueOf(steps.get(0))))
                .andExpect(jsonPath("$.steps[0].completedByMemberId").value("11"))
                .andExpect(jsonPath("$.steps[1].text").value("초안 다시 쓰기"))
                .andExpect(jsonPath("$.steps[1].completedAt").value((Object) null));

        assertThat(events(taskId).subList(before, events(taskId).size()))
                .contains("REOPENED", "EDITED")
                .doesNotContain("COMPLETED");
    }

    @Test
    @DisplayName("완료한 단계를 지우고 새 단계를 넣으면 업무가 다시 열린다")
    void removingCompletedStepReopens() throws Exception {
        long taskId = assignedTask("목차", "초안");
        List<Long> steps = stepIds(taskId);
        signInMate();
        completeAll(taskId);
        int before = events(taskId).size();

        replace(taskId, List.of(step(steps.get(0), "목차"), step(null, "발표 연습")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("IN_PROGRESS"))
                .andExpect(jsonPath("$.progressPercent").value(50))
                .andExpect(jsonPath("$.steps.length()").value(2))
                .andExpect(jsonPath("$.steps[1].text").value("발표 연습"))
                .andExpect(jsonPath("$.steps[1].position").value(1))
                .andExpect(jsonPath("$.steps[1].completedAt").value((Object) null));

        assertThat(events(taskId).subList(before, events(taskId).size())).contains("REOPENED", "EDITED");
    }

    @Test
    @DisplayName("단계 순서를 바꾸면 완료 기록을 유지하고 EDITED 이력")
    void reorderKeepsCompletion() throws Exception {
        long taskId = assignedTask("목차", "초안");
        List<Long> steps = stepIds(taskId);
        signInMate();
        check(taskId, steps.get(0), true).andExpect(status().isOk());
        int before = events(taskId).size();

        replace(taskId, List.of(step(steps.get(1), "초안"), step(steps.get(0), "목차")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.progressPercent").value(50))
                .andExpect(jsonPath("$.steps[0].id").value(String.valueOf(steps.get(1))))
                .andExpect(jsonPath("$.steps[1].id").value(String.valueOf(steps.get(0))))
                .andExpect(jsonPath("$.steps[1].completedByMemberId").value("11"));

        assertThat(events(taskId).subList(before, events(taskId).size())).containsExactly("EDITED");
    }

    @Test
    @DisplayName("단계가 없거나 문구가 비었거나 정의하지 않은 필드가 있으면 400이고 구성은 그대로")
    void invalidStepRequestsRejected() throws Exception {
        long taskId = assignedTask("목차");
        long stepId = stepIds(taskId).get(0);
        signInMate();
        int version = version(taskId);

        for (List<Map<String, Object>> steps : List.of(
                List.<Map<String, Object>>of(),
                List.of(step(null, "")),
                List.of(Map.<String, Object>of("id", String.valueOf(stepId))),
                List.of(step(null, "가".repeat(501))),
                List.of(Map.<String, Object>of("text", "목차", "completedAt", NOW.toString())))) {
            assertInvalid(replace(taskId, steps));
        }
        String path = "/api/v1/rooms/{r}/tasks/{t}/steps/{s}/completion";
        assertInvalid(send(put(path, ROOM, taskId, stepId), Map.of("version", version)));
        assertInvalid(send(put(path, ROOM, taskId, stepId), Map.of("completed", true)));
        assertInvalid(send(put(path, ROOM, taskId, stepId),
                Map.of("version", version, "completed", true, "memberId", "12")));

        assertThat(stepTexts(taskId)).containsExactly("목차");
        assertThat(version(taskId)).isEqualTo(version);
    }

    @Test
    @DisplayName("체크리스트 수정에 다른 업무의 step id가 있으면 404이고 두 업무 모두 그대로")
    void replaceWithStepOfAnotherTaskNotFound() throws Exception {
        long taskId = assignedTask("목차");
        long otherTask = createTask("남의 단계");
        long ownStep = stepIds(taskId).get(0);
        long foreignStep = stepIds(otherTask).get(0);
        signInMate();
        int version = version(taskId);
        List<String> before = events(taskId);

        assertNotFound(replace(taskId, List.of(step(ownStep, "목차"), step(foreignStep, "가로채기"))));

        assertThat(stepTexts(taskId)).containsExactly("목차");
        assertThat(stepTexts(otherTask)).containsExactly("남의 단계");
        assertThat(version(taskId)).isEqualTo(version);
        assertThat(events(taskId)).isEqualTo(before);
    }

    @Test
    @DisplayName("체크리스트 수정에 같은 step id가 두 번 있으면 400이고 구성은 그대로")
    void replaceWithDuplicatedStepIdRejected() throws Exception {
        long taskId = assignedTask("목차", "초안");
        long stepId = stepIds(taskId).get(0);
        signInMate();
        int version = version(taskId);
        List<String> before = events(taskId);

        assertInvalid(replace(taskId, List.of(step(stepId, "목차"), step(stepId, "목차 복사"))));

        assertThat(stepTexts(taskId)).containsExactly("목차", "초안");
        assertThat(version(taskId)).isEqualTo(version);
        assertThat(events(taskId)).isEqualTo(before);
    }

    @Test
    @DisplayName("지금 구성 그대로인 체크리스트 수정은 version과 이력을 늘리지 않는다")
    void unchangedStepsKeepVersionAndEvents() throws Exception {
        long taskId = assignedTask("목차", "초안");
        List<Long> steps = stepIds(taskId);
        signInMate();
        check(taskId, steps.get(0), true).andExpect(status().isOk());
        int version = version(taskId);
        List<String> before = events(taskId);

        replace(taskId, List.of(step(steps.get(0), "목차"), step(steps.get(1), "초안")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(version))
                .andExpect(jsonPath("$.steps[0].completedByMemberId").value("11"));

        assertThat(version(taskId)).isEqualTo(version);
        assertThat(events(taskId)).isEqualTo(before);
    }

    @Test
    @DisplayName("completed가 문자열 \"true\"면 400이고 단계는 체크되지 않는다")
    void completedAsStringRejected() throws Exception {
        long taskId = assignedTask("목차");
        long stepId = stepIds(taskId).get(0);
        signInMate();
        int version = version(taskId);

        assertInvalid(send(put("/api/v1/rooms/{r}/tasks/{t}/steps/{s}/completion", ROOM, taskId, stepId),
                Map.of("version", version, "completed", "true")));

        assertThat(checkedCount(taskId)).isZero();
        assertThat(version(taskId)).isEqualTo(version);
    }

    // ---------------------------------------------------------------------------
    // A059 할 일 수정
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("내용을 수정하면 값이 바뀌고 version이 1 오르며 EDITED 이력")
    void patchContent() throws Exception {
        long taskId = assignedTask("목차");
        signInMate();
        int version = version(taskId);
        int before = events(taskId).size();

        patchTask(taskId, Map.of("title", "최종 발표 자료", "description", "10장 이내",
                "requiredSkills", List.of("design"), "estimatedMinutes", 120))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.title").value("최종 발표 자료"))
                .andExpect(jsonPath("$.description").value("10장 이내"))
                .andExpect(jsonPath("$.requiredSkills[0]").value("design"))
                .andExpect(jsonPath("$.estimatedMinutes").value(120))
                .andExpect(jsonPath("$.version").value(version + 1))
                // 보내지 않은 필드는 그대로다
                .andExpect(jsonPath("$.dueAt").value(DUE.toString()))
                .andExpect(jsonPath("$.assigneeMemberId").value("11"));

        assertThat(version(taskId)).isEqualTo(version + 1);
        assertThat(events(taskId).subList(before, events(taskId).size())).containsExactly("EDITED");
    }

    @Test
    @DisplayName("마감을 바꾸면 DUE_CHANGED 이력에 전후 값이 남는다")
    void patchDueAt() throws Exception {
        long taskId = assignedTask("목차");
        signInMate();
        int before = events(taskId).size();

        patchTask(taskId, Map.of("dueAt", "2026-12-22T18:00:00+09:00"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dueAt").value(NEW_DUE.toString()));

        assertThat(events(taskId).subList(before, events(taskId).size())).containsExactly("DUE_CHANGED");
        // payload의 키 이름은 정해지지 않았으므로 전후 시각이 들어 있는지만 본다
        assertThat(jdbc.queryForObject("select payload::text from task_events where kind = 'DUE_CHANGED'",
                String.class)).contains(DUE.toString(), NEW_DUE.toString());
    }

    @Test
    @DisplayName("평가 연결을 일부만 바꾸는 PATCH가 성공한다(겹치는 항목 유지)")
    void patchRubricLinksPartially() throws Exception {
        Map<String, Object> input = input("목차");
        input.put("rubricItemIds", List.of("1", "2"));
        long taskId = create(input);
        currentMember.signIn(ROOM, ME, true);
        int before = events(taskId).size();

        String body = patchTask(taskId, Map.of("rubricItemIds", List.of("2", "3")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(JsonPath.<List<String>>read(body, "$.rubricItemIds")).containsExactlyInAnyOrder("2", "3");
        assertThat(jdbc.queryForList("select rubric_item_id from task_rubric_links where task_id = ? "
                + "order by rubric_item_id", Long.class, taskId)).containsExactly(2L, 3L);
        assertThat(events(taskId).subList(before, events(taskId).size())).containsExactly("EDITED");
    }

    @Test
    @DisplayName("지금 값과 같은 PATCH는 version과 이력을 늘리지 않는다")
    void unchangedPatchKeepsVersionAndEvents() throws Exception {
        long taskId = assignedTask("목차");
        signInMate();
        int version = version(taskId);
        List<String> before = events(taskId);

        // 마감은 같은 시각을 다른 offset으로 보낸다
        patchTask(taskId, Map.of("title", "발표 자료 만들기", "dueAt", "2026-12-20T18:00:00+09:00",
                "requiredSkills", List.of("ppt"), "estimatedMinutes", 90))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").value(version));

        assertThat(version(taskId)).isEqualTo(version);
        assertThat(events(taskId)).isEqualTo(before);
    }

    @Test
    @DisplayName("version 외에 바꿀 필드가 없는 빈 PATCH는 400")
    void emptyPatchRejected() throws Exception {
        long taskId = assignedTask("목차");
        signInMate();
        int version = version(taskId);
        List<String> before = events(taskId);

        assertInvalid(patchTask(taskId, Map.of()));

        assertThat(version(taskId)).isEqualTo(version);
        assertThat(events(taskId)).isEqualTo(before);
    }

    @Test
    @DisplayName("version이 없거나 정의하지 않은 필드, 규칙에 어긋난 값이 있는 PATCH는 400")
    void invalidPatchRejected() throws Exception {
        long taskId = assignedTask("목차");
        signInMate();
        int version = version(taskId);

        assertInvalid(send(patch("/api/v1/rooms/{r}/tasks/{t}", ROOM, taskId), Map.of("title", "새 제목")));
        // 상태는 단계 체크로만 바뀐다
        for (Map<String, Object> fields : List.<Map<String, Object>>of(
                Map.of("status", "DONE"),
                Map.of("title", ""),
                Map.of("title", "가".repeat(201)),
                Map.of("estimatedMinutes", 0),
                Map.of("dueAt", "2026-12-22"))) {
            assertInvalid(patchTask(taskId, fields));
        }

        assertThat(version(taskId)).isEqualTo(version);
    }

    // ---------------------------------------------------------------------------
    // 세 API 공통: version, 권한, 상태, 방 격리
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("지난 version은 409 VERSION_CONFLICT이고 아무것도 바뀌지 않는다")
    void staleVersionRejected() throws Exception {
        long taskId = assignedTask("목차", "초안");
        List<Long> steps = stepIds(taskId);
        signInMate();
        int stale = version(taskId);
        check(taskId, steps.get(0), true).andExpect(status().isOk());
        int version = version(taskId);
        List<String> before = events(taskId);

        for (ResultActions result : List.of(
                patchTask(taskId, stale, Map.of("title", "덮어쓰기")),
                replace(taskId, stale, List.of(step(null, "덮어쓰기"))),
                check(taskId, steps.get(1), stale, true))) {
            result.andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("VERSION_CONFLICT"));
        }

        assertThat(version(taskId)).isEqualTo(version);
        assertThat(events(taskId)).isEqualTo(before);
        assertThat(stepTexts(taskId)).containsExactly("목차", "초안");
        assertThat(checkedCount(taskId)).isEqualTo(1);
    }

    @Test
    @DisplayName("담당자도 방장도 아니면 403(응답 전 제안 대상 포함)")
    void onlyAssigneeOrOwner() throws Exception {
        long taskId = assignedTask("목차");
        long stepId = stepIds(taskId).get(0);
        // MATE가 담당인 채로 THIRD에게 교체 제안만 해 둔다
        assignments.proposeDirect(ROOM, taskId, THIRD, "교체 제안", false);

        for (long memberId : new long[] {ME, THIRD}) {
            currentMember.signIn(ROOM, memberId, false);
            assertAllForbidden(taskId, stepId);
        }
        assertThat(stepTexts(taskId)).containsExactly("목차");
        assertThat(checkedCount(taskId)).isZero();

        // 방장은 담당자가 아니어도 할 수 있다
        currentMember.signIn(ROOM, ME, true);
        patchTask(taskId, Map.of("title", "방장이 수정")).andExpect(status().isOk());
        replace(taskId, List.of(step(stepId, "방장이 수정"))).andExpect(status().isOk());
        check(taskId, stepId, true).andExpect(status().isOk());
    }

    @Test
    @DisplayName("담당이 교체되면 이전 담당자는 403")
    void previousAssigneeForbidden() throws Exception {
        long taskId = assignedTask("목차");
        long stepId = stepIds(taskId).get(0);
        assignments.proposeDirect(ROOM, taskId, THIRD, "담당 교체", false);
        acceptOpenOffer(taskId, THIRD);

        signInMate();
        assertAllForbidden(taskId, stepId);

        currentMember.signIn(ROOM, THIRD, false);
        check(taskId, stepId, true).andExpect(status().isOk());
    }

    @Test
    @DisplayName("담당자가 없으면 방장만 수정·체크할 수 있다")
    void unassignedTaskOnlyOwner() throws Exception {
        long taskId = createTask("목차");
        long stepId = stepIds(taskId).get(0);

        signInMate();
        assertAllForbidden(taskId, stepId);

        currentMember.signIn(ROOM, ME, true);
        patchTask(taskId, Map.of("title", "방장이 수정")).andExpect(status().isOk());
        replace(taskId, List.of(step(stepId, "방장이 수정"))).andExpect(status().isOk());
        check(taskId, stepId, true)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DONE"));
    }

    @Test
    @DisplayName("CANCELLED 업무는 수정·구성 변경·체크 모두 409")
    void cancelledTaskRejected() throws Exception {
        long taskId = assignedTask("목차");
        long stepId = stepIds(taskId).get(0);
        jdbc.update("update tasks set status = 'CANCELLED' where id = ?", taskId);
        currentMember.signIn(ROOM, ME, true);
        List<String> before = events(taskId);

        for (ResultActions result : List.of(
                patchTask(taskId, Map.of("title", "취소 후 수정")),
                replace(taskId, List.of(step(null, "새 단계"))),
                check(taskId, stepId, true))) {
            result.andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("INVALID_STATE"));
        }

        assertThat(statusOf(taskId)).isEqualTo("CANCELLED");
        assertThat(stepTexts(taskId)).containsExactly("목차");
        assertThat(events(taskId)).isEqualTo(before);
    }

    @Test
    @DisplayName("다른 방의 업무는 404, 방 구성원이 아니면 403, 인증하지 않으면 401")
    void roomIsolation() throws Exception {
        long taskId = createTask("목차");
        long stepId = stepIds(taskId).get(0);
        String patchPath = "/api/v1/rooms/{r}/tasks/{t}";
        String stepsPath = "/api/v1/rooms/{r}/tasks/{t}/steps";
        String checkPath = "/api/v1/rooms/{r}/tasks/{t}/steps/{s}/completion";
        Map<String, Object> patchBody = Map.of("version", 1, "title", "남의 방");
        Map<String, Object> stepsBody = Map.of("version", 1, "steps", List.of(step(null, "남의 방")));
        Map<String, Object> checkBody = Map.of("version", 1, "completed", true);

        // 방 구성원이 아닌 상태
        send(patch(patchPath, OTHER_ROOM, taskId), patchBody).andExpect(status().isForbidden());
        send(put(stepsPath, OTHER_ROOM, taskId), stepsBody).andExpect(status().isForbidden());
        send(put(checkPath, OTHER_ROOM, taskId, stepId), checkBody).andExpect(status().isForbidden());

        // 다른 방의 방장이어도 URL의 방에 없는 업무는 존재를 알려 주지 않는다
        currentMember.signIn(OTHER_ROOM, ME, true);
        clock.setRoomNow(OTHER_ROOM, NOW);
        clock.setRoomZone(OTHER_ROOM, ZoneId.of("Asia/Seoul"));
        assertNotFound(send(patch(patchPath, OTHER_ROOM, taskId), patchBody));
        assertNotFound(send(put(stepsPath, OTHER_ROOM, taskId), stepsBody));
        assertNotFound(send(put(checkPath, OTHER_ROOM, taskId, stepId), checkBody));

        currentMember.signOut();
        send(patch(patchPath, ROOM, taskId), patchBody).andExpect(status().isUnauthorized());
        send(put(stepsPath, ROOM, taskId), stepsBody).andExpect(status().isUnauthorized());
        send(put(checkPath, ROOM, taskId, stepId), checkBody).andExpect(status().isUnauthorized());

        assertThat(version(taskId)).isEqualTo(1);
        assertThat(stepTexts(taskId)).containsExactly("목차");
    }

    // ---------------------------------------------------------------------------
    // 준비용 도우미
    // ---------------------------------------------------------------------------

    private static Map<String, Object> input(String... stepTexts) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("title", "발표 자료 만들기");
        body.put("dueAt", DUE.toString());
        body.put("requiredSkills", List.of("ppt"));
        body.put("estimatedMinutes", 90);
        body.put("stepTexts", List.of(stepTexts));
        return body;
    }

    private long create(Map<String, Object> input) throws Exception {
        String body = mvc.perform(post("/api/v1/rooms/{r}/tasks", ROOM)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(input)))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return Long.parseLong(JsonPath.read(body, "$.id"));
    }

    private long createTask(String... stepTexts) throws Exception {
        return create(input(stepTexts));
    }

    // MATE가 수락해 담당하는 업무. 요청자(currentMember)는 바꾸지 않는다
    private long assignedTask(String... stepTexts) throws Exception {
        long taskId = createTask(stepTexts);
        assignments.proposeByAgent(ROOM, taskId, MATE, "발표 자료 경험");
        acceptOpenOffer(taskId, MATE);
        return taskId;
    }

    private void acceptOpenOffer(long taskId, long memberId) {
        long offerId = jdbc.queryForObject(
                "select id from task_assignments where task_id = ? and status = 'PROPOSED'", Long.class, taskId);
        assignments.respond(ROOM, taskId, offerId, memberId, true, null);
    }

    private void signInMate() {
        currentMember.signIn(ROOM, MATE, false);
    }

    private void completeAll(long taskId) throws Exception {
        for (long stepId : stepIds(taskId)) {
            check(taskId, stepId, true).andExpect(status().isOk());
        }
    }

    private ResultActions send(MockHttpServletRequestBuilder request, Map<String, Object> body) throws Exception {
        return mvc.perform(request.contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    // version을 넘기지 않는 도우미는 DB의 최신 version을 보낸다
    private ResultActions patchTask(long taskId, Map<String, Object> fields) throws Exception {
        return patchTask(taskId, version(taskId), fields);
    }

    private ResultActions patchTask(long taskId, int version, Map<String, Object> fields) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>(fields);
        body.put("version", version);
        return send(patch("/api/v1/rooms/{r}/tasks/{t}", ROOM, taskId), body);
    }

    private static Map<String, Object> step(Long id, String text) {
        return id == null ? Map.of("text", text) : Map.of("id", String.valueOf(id), "text", text);
    }

    private ResultActions replace(long taskId, List<Map<String, Object>> steps) throws Exception {
        return replace(taskId, version(taskId), steps);
    }

    private ResultActions replace(long taskId, int version, List<Map<String, Object>> steps) throws Exception {
        return send(put("/api/v1/rooms/{r}/tasks/{t}/steps", ROOM, taskId),
                Map.of("version", version, "steps", steps));
    }

    private ResultActions check(long taskId, long stepId, boolean completed) throws Exception {
        return check(taskId, stepId, version(taskId), completed);
    }

    private ResultActions check(long taskId, long stepId, int version, boolean completed) throws Exception {
        return send(put("/api/v1/rooms/{r}/tasks/{t}/steps/{s}/completion", ROOM, taskId, stepId),
                Map.of("version", version, "completed", completed));
    }

    private List<Long> stepIds(long taskId) {
        return jdbc.queryForList("select id from task_steps where task_id = ? order by position", Long.class,
                taskId);
    }

    private List<String> stepTexts(long taskId) {
        return jdbc.queryForList("select text from task_steps where task_id = ? order by position", String.class,
                taskId);
    }

    private int checkedCount(long taskId) {
        return jdbc.queryForObject("select count(completed_at) from task_steps where task_id = ?", Integer.class,
                taskId);
    }

    private int version(long taskId) {
        return jdbc.queryForObject("select version from tasks where id = ?", Integer.class, taskId);
    }

    private String statusOf(long taskId) {
        return jdbc.queryForObject("select status from tasks where id = ?", String.class, taskId);
    }

    private List<String> events(long taskId) {
        return jdbc.queryForList("select kind from task_events where task_id = ? order by id", String.class, taskId);
    }

    // 생성과 담당 수락(CREATED, ASSIGNED) 이후에 쌓인 이력
    private List<String> newEventKinds(long taskId) {
        return events(taskId).stream()
                .filter(kind -> !kind.equals("CREATED") && !kind.equals("ASSIGNED"))
                .toList();
    }

    private void assertAllForbidden(long taskId, long stepId) throws Exception {
        for (ResultActions result : List.of(
                patchTask(taskId, Map.of("title", "권한 없는 수정")),
                replace(taskId, List.of(step(null, "권한 없는 단계"))),
                check(taskId, stepId, true))) {
            result.andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        }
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
