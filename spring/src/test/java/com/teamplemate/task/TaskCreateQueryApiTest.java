/*
 * 할 일 생성과 조회의 수용 기준을 고정하는 통합 테스트(이슈 #26 작업 3).
 * 대상: A056(보드), A057(직접 추가), A058(상세), A065(변경 근거), 회의록 확정에서 부르는
 *       TaskCreationService.createFromMinutes, 다른 유스케이스가 쓰는 TaskQueryService.openTasks.
 * 기준: PRD F-10, 설계 2026-12-14-task-assignment-design.md 5절, API 명세 1절과 openapi.json.
 *
 * HTTP는 MockMvc로 실제 컨트롤러를 호출하고, DB는 Testcontainers의 PostgreSQL을 쓴다.
 * A 도메인(인증, 방 시각, 마일스톤)은 Fake로 바꿔 끼운다. 시각은 Fake에 넣은 고정값만 쓴다.
 * 담당 제안·수락 API는 다음 작업이라, "담당자가 있는 업무"처럼 아직 API로 만들 수 없는 상태는 SQL로 넣는다.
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
import com.teamplemate.task.entity.TaskEventKind;
import com.teamplemate.task.port.FakeAssigneeCandidatePort;
import com.teamplemate.task.service.TaskCreationService;
import com.teamplemate.task.service.TaskCreationService.ExistingTaskLink;
import com.teamplemate.task.service.TaskCreationService.MinutesCandidate;
import com.teamplemate.task.service.TaskEventRecorder;
import com.teamplemate.task.service.TaskQueryService;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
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
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;
// Spring Boot 4의 기본 JSON 라이브러리는 Jackson 3(tools.jackson)이다
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class TaskCreateQueryApiTest {

    private static final long ROOM = 1L;
    private static final long OTHER_ROOM = 2L;
    /** 요청을 보내는 팀원. */
    private static final long ME = 10L;
    private static final long MATE = 11L;
    /** 방의 "지금". 모든 테스트가 이 시각에서 시작한다. */
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");
    /** 지금보다 뒤인 마감. 한국 시간 표기라 저장·응답에서는 09:00Z여야 한다. */
    private static final String DUE = "2026-12-20T18:00:00+09:00";

    private final JsonMapper json = new JsonMapper();
    private final MockMvc mvc;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final TaskCreationService creation;
    private final TaskQueryService queries;
    private final TaskEventRecorder recorder;
    private final FakeCurrentMemberPort currentMember;
    private final FakeRoomClockPort clock;
    private final FakeAssigneeCandidatePort candidates;
    private final FakeMilestonePort milestones;

    @Autowired
    TaskCreateQueryApiTest(WebApplicationContext context, JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager, TaskCreationService creation, TaskQueryService queries,
            TaskEventRecorder recorder, FakeCurrentMemberPort currentMember, FakeRoomClockPort clock,
            FakeAssigneeCandidatePort candidates, FakeMilestonePort milestones) {
        this.mvc = MockMvcBuilders.webAppContextSetup(context).build();
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactionManager);
        this.creation = creation;
        this.queries = queries;
        this.recorder = recorder;
        this.currentMember = currentMember;
        this.clock = clock;
        this.candidates = candidates;
        this.milestones = milestones;
    }

    // 컨테이너와 컨텍스트를 테스트끼리 함께 쓰므로 매번 DB와 Fake를 비우고 같은 상태에서 시작한다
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
    }

    // ---------------------------------------------------------------------------
    // A057 직접 추가
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("직접 추가하면 201이고 TODO, 진행률 0, 담당 null, CREATED 이력이 남는다")
    void createManually() throws Exception {
        milestones.setDueOn(ROOM, 5L, java.time.LocalDate.parse("2026-12-25"));
        Map<String, Object> body = input("발표 자료 만들기");
        body.put("description", "10장 안팎");
        body.put("milestoneId", "5");
        body.put("rubricItemIds", List.of("7", "8"));

        String response = create(ROOM, body)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").isString())
                .andExpect(jsonPath("$.roomId").value("1"))
                .andExpect(jsonPath("$.title").value("발표 자료 만들기"))
                .andExpect(jsonPath("$.description").value("10장 안팎"))
                .andExpect(jsonPath("$.status").value("TODO"))
                .andExpect(jsonPath("$.overdue").value(false))
                .andExpect(jsonPath("$.version").value(1))
                .andExpect(jsonPath("$.progressPercent").value(0))
                .andExpect(jsonPath("$.milestoneId").value("5"))
                .andExpect(jsonPath("$.estimatedMinutes").value(90))
                .andExpect(jsonPath("$.requiredSkills[0]").value("ppt"))
                .andExpect(jsonPath("$.rubricItemIds.length()").value(2))
                .andExpect(jsonPath("$.steps.length()").value(2))
                .andExpect(jsonPath("$.steps[0].id").isString())
                .andExpect(jsonPath("$.steps[0].text").value("목차 잡기"))
                .andExpect(jsonPath("$.steps[0].position").value(0))
                .andExpect(jsonPath("$.steps[1].text").value("슬라이드 작성"))
                .andExpect(jsonPath("$.steps[1].position").value(1))
                .andReturn().getResponse().getContentAsString();

        // 값이 null인 항목도 키는 있어야 하고(required), 정의되지 않은 키는 없어야 한다(additionalProperties=false)
        Map<String, Object> task = JsonPath.read(response, "$");
        assertThat(task).containsOnlyKeys("id", "roomId", "title", "description", "dueAt", "status", "overdue",
                "version", "assigneeMemberId", "progressPercent", "steps", "rubricItemIds", "milestoneId",
                "estimatedMinutes", "requiredSkills");
        assertThat(task.get("assigneeMemberId")).isNull();
        Map<String, Object> step = JsonPath.read(response, "$.steps[0]");
        assertThat(step).containsOnlyKeys("id", "text", "position", "completedAt", "completedByMemberId");
        assertThat(instant(response, "$.dueAt")).isEqualTo(Instant.parse("2026-12-20T09:00:00Z"));

        long taskId = id(response);
        assertThat(jdbc.queryForMap("select source, is_active, meeting_id from tasks where id = ?", taskId))
                .containsEntry("source", "MANUAL")
                .containsEntry("is_active", true)
                .containsEntry("meeting_id", null);

        // 이력은 A065로 확인한다. 시각은 서버 시계가 아니라 방의 시각이어야 한다(F-17)
        String events = mvc.perform(get("/api/v1/rooms/{r}/tasks/{t}/events", ROOM, taskId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").isString())
                .andExpect(jsonPath("$.items[0].kind").value("CREATED"))
                .andExpect(jsonPath("$.items[0].actorMemberId").value("10"))
                .andReturn().getResponse().getContentAsString();
        assertThat(instant(events, "$.items[0].occurredAt")).isEqualTo(NOW);
        assertThat(JsonPath.<String>read(events, "$.items[0].summary")).isNotBlank();
        Map<String, Object> event = JsonPath.read(events, "$.items[0]");
        assertThat(event).containsOnlyKeys("id", "kind", "actorMemberId", "occurredAt", "summary");
        Map<String, Object> page = JsonPath.read(events, "$");
        assertThat(page).containsOnlyKeys("items", "nextCursor");
        assertThat(page.get("nextCursor")).isNull();
    }

    @Test
    @DisplayName("단계가 없으면 400")
    void emptyStepsRejected() throws Exception {
        Map<String, Object> body = input("단계 없음");
        body.put("stepTexts", List.of());

        assertRejected(create(ROOM, body));
    }

    @Test
    @DisplayName("단계 문구가 빈 문자열이면 400")
    void blankStepTextRejected() throws Exception {
        Map<String, Object> body = input("빈 단계");
        body.put("stepTexts", List.of("목차 잡기", ""));

        assertRejected(create(ROOM, body));
    }

    @Test
    @DisplayName("필수 항목(제목, 마감, 필요 스킬, 추정 시간, 단계)이 빠지면 400")
    void missingRequiredFieldRejected() throws Exception {
        for (String field : List.of("title", "dueAt", "requiredSkills", "estimatedMinutes", "stepTexts")) {
            Map<String, Object> body = input("필수 항목 누락");
            body.remove(field);

            assertRejected(create(ROOM, body));
        }
    }

    @Test
    @DisplayName("제목이 비었거나 추정 시간이 1분 미만이면 400")
    void invalidValueRejected() throws Exception {
        assertRejected(create(ROOM, input("")));

        Map<String, Object> body = input("추정 0분");
        body.put("estimatedMinutes", 0);
        assertRejected(create(ROOM, body));
    }

    @Test
    @DisplayName("Idempotency-Key가 없으면 400")
    void missingIdempotencyKeyRejected() throws Exception {
        ResultActions result = mvc.perform(post("/api/v1/rooms/{r}/tasks", ROOM)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(input("키 없음"))));

        assertRejected(result);
    }

    @Test
    @DisplayName("정의되지 않은 필드 status는 400이고 저장되지 않는다")
    void unknownFieldRejected() throws Exception {
        Map<String, Object> body = input("상태를 직접 지정");
        body.put("status", "DONE");

        assertRejected(create(ROOM, body));
    }

    @Test
    @DisplayName("offset 없는 dueAt은 400")
    void dueAtWithoutOffsetRejected() throws Exception {
        Map<String, Object> body = input("offset 없음");
        body.put("dueAt", "2026-12-20T18:00:00");

        assertRejected(create(ROOM, body));
    }

    @Test
    @DisplayName("dueAt에 숫자를 넣으면 400")
    void numericDueAtRejected() throws Exception {
        Map<String, Object> body = input("숫자 마감");
        body.put("dueAt", 1797757200);

        assertRejected(create(ROOM, body));
    }

    @Test
    @DisplayName("estimatedMinutes가 문자열 \"30\"이나 소수 1.5면 400")
    void nonIntegerEstimatedMinutesRejected() throws Exception {
        for (Object wrong : new Object[] {"30", 1.5}) {
            Map<String, Object> body = input("정수가 아닌 추정 시간");
            body.put("estimatedMinutes", wrong);

            assertRejected(create(ROOM, body));
        }
    }

    @Test
    @DisplayName("Idempotency-Key가 공백이면 400")
    void blankIdempotencyKeyRejected() throws Exception {
        ResultActions result = mvc.perform(post("/api/v1/rooms/{r}/tasks", ROOM)
                .header("Idempotency-Key", "   ")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(input("공백 키"))));

        assertRejected(result);
    }

    // DB 컬럼 길이(title 200, 단계 500)를 넘는 값이 500 오류로 새지 않게 막는 테스트
    @Test
    @DisplayName("제목이 200자, 단계 문구가 500자를 넘으면 400")
    void tooLongTextRejected() throws Exception {
        assertRejected(create(ROOM, input("가".repeat(201))));

        Map<String, Object> body = input("긴 단계");
        body.put("stepTexts", List.of("가".repeat(501)));
        assertRejected(create(ROOM, body));
    }

    // ---------------------------------------------------------------------------
    // 접근 제어
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("방 구성원이 아니면 생성·목록·상세·이력 모두 403이고 저장되지 않는다")
    void nonMemberForbidden() throws Exception {
        long taskId = createTask("남의 방 업무");

        // OTHER_ROOM은 signIn 하지 않았으므로 구성원이 아닌 방이다
        create(OTHER_ROOM, input("끼워 넣기"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mvc.perform(get("/api/v1/rooms/{r}/tasks", OTHER_ROOM)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/rooms/{r}/tasks/{t}", OTHER_ROOM, taskId)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/rooms/{r}/tasks/{t}/events", OTHER_ROOM, taskId))
                .andExpect(status().isForbidden());

        assertThat(count("tasks")).isEqualTo(1);
    }

    @Test
    @DisplayName("인증하지 않은 요청은 401")
    void unauthenticatedRejected() throws Exception {
        currentMember.signOut();

        mvc.perform(get("/api/v1/rooms/{r}/tasks", ROOM))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        create(ROOM, input("로그인 안 함")).andExpect(status().isUnauthorized());
        assertThat(count("tasks")).isZero();
    }

    @Test
    @DisplayName("다른 방의 taskId는 404")
    void taskOfAnotherRoomNotFound() throws Exception {
        long taskId = createTask("1번 방 업무");
        // 두 방 모두의 구성원이어도 URL의 방과 업무의 방이 다르면 없는 것으로 답한다
        currentMember.signIn(OTHER_ROOM, ME, true);
        clock.setRoomNow(OTHER_ROOM, NOW);
        clock.setRoomZone(OTHER_ROOM, ZoneId.of("Asia/Seoul"));

        assertNotFound(mvc.perform(get("/api/v1/rooms/{r}/tasks/{t}", OTHER_ROOM, taskId)));
        assertNotFound(mvc.perform(get("/api/v1/rooms/{r}/tasks/{t}/events", OTHER_ROOM, taskId)));
        mvc.perform(get("/api/v1/rooms/{r}/tasks", OTHER_ROOM))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(0));
    }

    @Test
    @DisplayName("없는 taskId는 404")
    void unknownTaskNotFound() throws Exception {
        assertNotFound(mvc.perform(get("/api/v1/rooms/{r}/tasks/{t}", ROOM, 999)));
        assertNotFound(mvc.perform(get("/api/v1/rooms/{r}/tasks/{t}/events", ROOM, 999)));
    }

    // ---------------------------------------------------------------------------
    // A056 목록, A058 상세
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("상세는 진행률과 담당자를 코드가 계산해 돌려준다")
    void detailShowsProgressAndAssignee() throws Exception {
        long taskId = createTask("절반 끝난 업무");
        checkFirstStep(taskId);
        accept(taskId, MATE);

        mvc.perform(get("/api/v1/rooms/{r}/tasks/{t}", ROOM, taskId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(String.valueOf(taskId)))
                .andExpect(jsonPath("$.progressPercent").value(50))
                .andExpect(jsonPath("$.assigneeMemberId").value("11"))
                .andExpect(jsonPath("$.steps[0].completedByMemberId").value("11"))
                .andExpect(jsonPath("$.steps[0].completedAt").isString())
                .andExpect(jsonPath("$.steps[1].completedAt").value((Object) null));
    }

    @Test
    @DisplayName("마감이 지난 미완료 업무는 overdue=true이고 status는 그대로")
    void overdueIsDerived() throws Exception {
        long open = createTask("안 끝난 업무");
        long done = createTask("끝난 업무");
        jdbc.update("update tasks set status = 'DONE' where id = ?", done);
        // 방의 시각만 마감 뒤로 옮긴다
        clock.setRoomNow(ROOM, Instant.parse("2026-12-21T00:00:00Z"));

        mvc.perform(get("/api/v1/rooms/{r}/tasks/{t}", ROOM, open))
                .andExpect(jsonPath("$.overdue").value(true))
                .andExpect(jsonPath("$.status").value("TODO"));
        mvc.perform(get("/api/v1/rooms/{r}/tasks/{t}", ROOM, done))
                .andExpect(jsonPath("$.overdue").value(false))
                .andExpect(jsonPath("$.status").value("DONE"));
        assertThat(jdbc.queryForObject("select status from tasks where id = ?", String.class, open))
                .isEqualTo("TODO");

        assertThat(listedIds("overdue", "true")).containsExactly(open);
        assertThat(listedIds("overdue", "false")).containsExactly(done);
    }

    @Test
    @DisplayName("목록은 활성 업무만 최신순으로 돌려주고 비활성(계획 초안) 업무는 숨긴다")
    void listShowsActiveTasksNewestFirst() throws Exception {
        long first = createTask("첫째");
        long hidden = createTask("계획 초안");
        long third = createTask("셋째");
        jdbc.update("update tasks set is_active = false where id = ?", hidden);

        String response = mvc.perform(get("/api/v1/rooms/{r}/tasks", ROOM))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(ids(response)).containsExactly(third, first);
        Map<String, Object> page = JsonPath.read(response, "$");
        assertThat(page).containsOnlyKeys("items", "nextCursor");
        assertThat(page.get("nextCursor")).isNull();
    }

    @Test
    @DisplayName("목록은 status와 assigneeMemberId로 거른다")
    void listFilters() throws Exception {
        long todo = createTask("할 일");
        long done = createTask("끝난 일");
        jdbc.update("update tasks set status = 'DONE' where id = ?", done);
        accept(todo, MATE);

        assertThat(listedIds("status", "DONE")).containsExactly(done);
        assertThat(listedIds("status", "TODO")).containsExactly(todo);
        assertThat(listedIds("assigneeMemberId", "11")).containsExactly(todo);
        assertThat(listedIds("assigneeMemberId", "10")).isEmpty();
    }

    @Test
    @DisplayName("목록은 limit 기본 20이고 cursor로 이어 읽는다")
    void listPaging() throws Exception {
        List<Long> newestFirst = new ArrayList<>();
        for (int i = 0; i < 21; i++) {
            newestFirst.add(0, createTask("업무 " + i));
        }

        String first = mvc.perform(get("/api/v1/rooms/{r}/tasks", ROOM))
                .andReturn().getResponse().getContentAsString();
        assertThat(ids(first)).containsExactlyElementsOf(newestFirst.subList(0, 20));
        String cursor = JsonPath.read(first, "$.nextCursor");
        assertThat(cursor).isNotBlank();

        String second = mvc.perform(get("/api/v1/rooms/{r}/tasks", ROOM).param("cursor", cursor))
                .andReturn().getResponse().getContentAsString();
        assertThat(ids(second)).containsExactly(newestFirst.get(20));
        assertThat((Object) JsonPath.read(second, "$.nextCursor")).isNull();

        assertThat(listedIds("limit", "100")).hasSize(21);
    }

    @Test
    @DisplayName("limit이 1~100을 벗어나거나 status 값이 정의에 없으면 400")
    void invalidQueryRejected() throws Exception {
        for (String[] query : new String[][] {{"limit", "0"}, {"limit", "101"}, {"status", "LATE"}}) {
            mvc.perform(get("/api/v1/rooms/{r}/tasks", ROOM).param(query[0], query[1]))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        }
    }

    @Test
    @DisplayName("cursor=abc는 목록과 변경 근거 모두 400")
    void invalidCursorRejected() throws Exception {
        long taskId = createTask("커서 확인");

        for (String path : new String[] {"/api/v1/rooms/{r}/tasks", "/api/v1/rooms/{r}/tasks/" + taskId + "/events"}) {
            mvc.perform(get(path, ROOM).param("cursor", "abc"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        }
    }

    @Test
    @DisplayName("변경 근거는 최신순이고 limit과 cursor로 이어 읽는다")
    void eventsPaging() throws Exception {
        long taskId = createTask("이력이 여러 개");
        // 수정 API는 다음 작업이라 기록 서비스를 직접 불러 이력을 하나 더 남긴다
        tx.executeWithoutResult(s -> recorder.record(taskId, MATE, TaskEventKind.EDITED, Map.of(),
                NOW.plus(1, ChronoUnit.HOURS)));

        String first = mvc.perform(get("/api/v1/rooms/{r}/tasks/{t}/events", ROOM, taskId).param("limit", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].kind").value("EDITED"))
                .andReturn().getResponse().getContentAsString();
        String cursor = JsonPath.read(first, "$.nextCursor");

        mvc.perform(get("/api/v1/rooms/{r}/tasks/{t}/events", ROOM, taskId)
                        .param("limit", "1").param("cursor", cursor))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].kind").value("CREATED"))
                .andExpect(jsonPath("$.nextCursor").value((Object) null));
    }

    // ---------------------------------------------------------------------------
    // 회의록 확정에서 생성(A051에서 A가 부른다)
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("회의록 생성: 확인한 후보를 source=MEETING 업무로 만들고 단계·평가 연결·이력을 남긴다")
    void createFromMinutes() throws Exception {
        List<Long> created = creation.createFromMinutes(ROOM, 30L, 1, 40L, ME, List.of(candidate("c1")), List.of());

        assertThat(created).hasSize(1);
        long taskId = created.get(0);
        assertThat(jdbc.queryForMap("select room_id, meeting_id, source, status, is_active, origin_job_id, "
                + "origin_candidate_key from tasks where id = ?", taskId))
                .containsEntry("room_id", ROOM)
                .containsEntry("meeting_id", 30L)
                .containsEntry("source", "MEETING")
                .containsEntry("status", "TODO")
                .containsEntry("is_active", true)
                .containsEntry("origin_job_id", 40L)
                .containsEntry("origin_candidate_key", "c1");

        mvc.perform(get("/api/v1/rooms/{r}/tasks/{t}", ROOM, taskId))
                .andExpect(jsonPath("$.title").value("회의 업무 c1"))
                .andExpect(jsonPath("$.steps.length()").value(2))
                .andExpect(jsonPath("$.rubricItemIds[0]").value("7"));
        mvc.perform(get("/api/v1/rooms/{r}/tasks/{t}/events", ROOM, taskId))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].kind").value("CREATED"))
                .andExpect(jsonPath("$.items[0].actorMemberId").value("10"));
    }

    @Test
    @DisplayName("회의록 생성: 같은 jobId+candidateKey로 두 번 불러도 업무는 1개이고 source=MEETING")
    void createFromMinutesIsIdempotent() {
        creation.createFromMinutes(ROOM, 30L, 1, 40L, ME, List.of(candidate("c1")), List.of());
        // 다시 시도하면서 후보가 하나 늘어난 경우: 새 후보만 만든다
        creation.createFromMinutes(ROOM, 30L, 1, 40L, ME, List.of(candidate("c1"), candidate("c2")), List.of());

        assertThat(jdbc.queryForList("select origin_candidate_key from tasks order by id", String.class))
                .containsExactly("c1", "c2");
        assertThat(jdbc.queryForList("select distinct source from tasks", String.class))
                .containsExactly("MEETING");
        assertThat(count("task_steps")).isEqualTo(4);
        assertThat(count("task_events")).isEqualTo(2);
    }

    @Test
    @DisplayName("회의록 생성: 기존 업무에 연결한 후보는 만들지 않는다")
    void linkedCandidateIsNotCreated() throws Exception {
        long existing = createTask("이미 있는 업무");

        creation.createFromMinutes(ROOM, 30L, 1, 40L, ME, List.of(candidate("c1"), candidate("c2")),
                List.of(new ExistingTaskLink("c1", existing)));

        assertThat(jdbc.queryForList("select origin_candidate_key from tasks where source = 'MEETING'",
                String.class)).containsExactly("c2");
        assertThat(count("tasks")).isEqualTo(2);
    }

    @Test
    @DisplayName("회의록 생성: 다른 방의 업무에 연결하면 404이고 아무것도 만들지 않는다")
    void linkToAnotherRoomNotFound() {
        currentMember.signIn(OTHER_ROOM, ME, true);
        clock.setRoomNow(OTHER_ROOM, NOW);
        clock.setRoomZone(OTHER_ROOM, ZoneId.of("Asia/Seoul"));
        long otherTask = creation.createFromMinutes(OTHER_ROOM, 31L, 1, 41L, ME, List.of(candidate("x")), List.of())
                .get(0);

        assertThatThrownBy(() -> creation.createFromMinutes(ROOM, 30L, 1, 40L, ME,
                List.of(candidate("c1"), candidate("c2")), List.of(new ExistingTaskLink("c2", otherTask))))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(ErrorCode.RESOURCE_NOT_FOUND));
        assertThat(count("tasks")).isEqualTo(1);
    }

    // 회의록 경로는 HTTP 검증을 거치지 않으므로 서비스가 같은 길이 제한을 지키는지 따로 확인한다
    @Test
    @DisplayName("회의록 생성: 제목·단계 문구·후보 키가 길이를 넘거나 단계가 없으면 400이고 아무것도 만들지 않는다")
    void invalidCandidateRejected() {
        List<MinutesCandidate> invalid = List.of(
                candidate("c2", "가".repeat(201), List.of("조사")),
                candidate("c2", "긴 단계", List.of("가".repeat(501))),
                candidate("c2", "단계 없음", List.of()),
                candidate("k".repeat(101), "긴 후보 키", List.of("조사")));

        for (MinutesCandidate wrong : invalid) {
            // 앞의 정상 후보까지 함께 취소되어야 한다
            assertThatThrownBy(() -> creation.createFromMinutes(ROOM, 30L, 1, 40L, ME,
                    List.of(candidate("c1"), wrong), List.of()))
                    .isInstanceOfSatisfying(ApiException.class,
                            e -> assertThat(e.code()).isEqualTo(ErrorCode.VALIDATION_ERROR));
        }
        assertThat(count("tasks")).isZero();
    }

    // ---------------------------------------------------------------------------
    // 열린 업무 조회(위험도·업무량 유스케이스가 쓴다)
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("열린 업무 조회는 끝나지 않은 활성 업무만 담당자·마감·진행률·마일스톤과 함께 돌려준다")
    void openTasks() throws Exception {
        milestones.setDueOn(ROOM, 5L, java.time.LocalDate.parse("2026-12-25"));
        Map<String, Object> body = input("진행 중");
        body.put("milestoneId", "5");
        long open = id(create(ROOM, body).andReturn().getResponse().getContentAsString());
        checkFirstStep(open);
        accept(open, MATE);
        long done = createTask("완료");
        jdbc.update("update tasks set status = 'DONE' where id = ?", done);
        long cancelled = createTask("취소");
        jdbc.update("update tasks set status = 'CANCELLED' where id = ?", cancelled);
        long inactive = createTask("계획 초안");
        jdbc.update("update tasks set is_active = false where id = ?", inactive);

        assertThat(queries.openTasks(ROOM))
                .extracting(t -> t.taskId(), t -> t.assigneeMemberId(), t -> t.dueAt(),
                        t -> t.progressPercent(), t -> t.milestoneId())
                .containsExactly(org.assertj.core.api.Assertions.tuple(
                        open, MATE, Instant.parse("2026-12-20T09:00:00Z"), 50, 5L));
        assertThat(queries.openTasks(OTHER_ROOM)).isEmpty();
    }

    // ---------------------------------------------------------------------------
    // 준비용 도우미
    // ---------------------------------------------------------------------------

    /** 필수 항목을 모두 채운 TaskInput. 테스트가 항목을 바꿔 쓸 수 있게 수정 가능한 Map으로 만든다. */
    private static Map<String, Object> input(String title) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("title", title);
        body.put("dueAt", DUE);
        body.put("requiredSkills", List.of("ppt"));
        body.put("estimatedMinutes", 90);
        body.put("stepTexts", List.of("목차 잡기", "슬라이드 작성"));
        return body;
    }

    /** 자원자가 없는 회의록 후보. 자원자의 담당 제안은 다음 작업의 범위다. */
    private static MinutesCandidate candidate(String key) {
        return new MinutesCandidate(key, "회의 업무 " + key, "회의에서 정한 일", null,
                Instant.parse("2026-12-20T09:00:00Z"), List.of("ppt"), 60, List.of("조사", "정리"), List.of(7L));
    }

    private static MinutesCandidate candidate(String key, String title, List<String> stepTexts) {
        return new MinutesCandidate(key, title, null, null, Instant.parse("2026-12-20T09:00:00Z"),
                List.of("ppt"), 60, stepTexts, List.of());
    }

    private ResultActions create(long roomId, Map<String, Object> body) throws Exception {
        return mvc.perform(post("/api/v1/rooms/{r}/tasks", roomId)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    private long createTask(String title) throws Exception {
        return id(create(ROOM, input(title))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
    }

    /** 400 VALIDATION_ERROR이고 업무가 저장되지 않았는지 확인한다. */
    private void assertRejected(ResultActions result) throws Exception {
        result.andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        assertThat(count("tasks")).isZero();
    }

    private static void assertNotFound(ResultActions result) throws Exception {
        result.andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RESOURCE_NOT_FOUND"));
    }

    /** 첫 단계를 MATE가 체크한 상태로 만든다(2단계 중 1개라 진행률 50). */
    private void checkFirstStep(long taskId) {
        jdbc.update("update task_steps set completed_at = now(), completed_by_member_id = ? "
                + "where task_id = ? and position = 0", MATE, taskId);
        jdbc.update("update tasks set status = 'IN_PROGRESS' where id = ?", taskId);
    }

    /** 담당 제안을 수락한 상태로 만든다. */
    private void accept(long taskId, long memberId) {
        Long assignmentId = jdbc.queryForObject("insert into task_assignments (task_id, member_id, status, reason, "
                + "score_snapshot, volunteered, proposed_at, responded_at, created_at, updated_at) "
                + "values (?, ?, 'ACCEPTED', '테스트 준비', "
                + "'{\"score\":1.0,\"ruleVersion\":\"assign-v1\",\"skillMatch\":0,\"availableMinutes\":0,"
                + "\"assignedMinutes\":0}'::jsonb, false, now(), now(), now(), now()) returning id",
                Long.class, taskId, memberId);
        jdbc.update("update tasks set current_assignment_id = ? where id = ?", assignmentId, taskId);
    }

    private int count(String table) {
        return jdbc.queryForObject("select count(*) from " + table, Integer.class);
    }

    private List<Long> listedIds(String name, String value) throws Exception {
        return ids(mvc.perform(get("/api/v1/rooms/{r}/tasks", ROOM).param(name, value))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
    }

    private static List<Long> ids(String page) {
        List<String> values = JsonPath.read(page, "$.items[*].id");
        return values.stream().map(Long::valueOf).toList();
    }

    private static long id(String task) {
        return Long.parseLong(JsonPath.read(task, "$.id"));
    }

    private static Instant instant(String body, String path) {
        return OffsetDateTime.parse(JsonPath.<String>read(body, path)).toInstant();
    }
}
