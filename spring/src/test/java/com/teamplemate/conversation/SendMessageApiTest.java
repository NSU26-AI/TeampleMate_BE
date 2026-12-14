/*
 * 팔로업 질문 도구와 팀 대화 조회의 수용 기준을 고정하는 통합 테스트(이슈 #28 작업 3).
 * 대상: A099 send_message, A070 팀 대화 조회, 팀 메시지 생성 규칙(Message.team).
 * 기준: task-3-brief, PRD F-11(하루 1회), API 명세 A070·A099, openapi ToolMessageInput·Message·MessagePage.
 *
 * 도구는 실행(agent_runs) 하나당 8회·쓰기 3회 한도가 있으므로(ToolBudgetTest),
 * send() 는 호출마다 새 실행을 만든다. 한도를 확인하는 테스트만 같은 실행을 다시 쓴다.
 * 시각은 방 시계(FakeRoomClockPort)로 고정한다. NOW 는 서울 시간 2026-12-14 09:00 이다.
 */
package com.teamplemate.conversation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.conversation.entity.Message;
import com.teamplemate.conversation.entity.MessageKind;
import com.teamplemate.conversation.entity.SenderKind;
import com.teamplemate.conversation.port.FakePushPort;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
@TestPropertySource(properties = "teamplemate.internal.service-token=" + SendMessageApiTest.TOKEN)
class SendMessageApiTest {

    static final String TOKEN = "test-internal-service-token";

    private static final long ROOM = 1L;
    private static final long OTHER_ROOM = 2L;
    private static final long ME = 10L;
    private static final long MATE = 11L;
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");
    private static final Instant DUE = Instant.parse("2026-12-15T00:00:00Z");
    private static final String QUESTION = "발표 자료는 어디까지 됐나요?";

    private final JsonMapper json = new JsonMapper();
    private final MockMvc mvc;
    private final JdbcTemplate jdbc;
    private final TaskCreationService creation;
    private final TaskAssignmentService assignments;
    private final FakeCurrentMemberPort currentMember;
    private final FakeRoomClockPort clock;
    private final FakeAssigneeCandidatePort candidates;
    private final FakePushPort push;

    @Autowired
    SendMessageApiTest(WebApplicationContext context, JdbcTemplate jdbc, TaskCreationService creation,
            TaskAssignmentService assignments, FakeCurrentMemberPort currentMember, FakeRoomClockPort clock,
            FakeAssigneeCandidatePort candidates, FakePushPort push) {
        this.mvc = mockMvcWithFilters(context);
        this.jdbc = jdbc;
        this.creation = creation;
        this.assignments = assignments;
        this.currentMember = currentMember;
        this.clock = clock;
        this.candidates = candidates;
        this.push = push;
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
        push.clear();
        for (long roomId : new long[] {ROOM, OTHER_ROOM}) {
            clock.setRoomNow(roomId, NOW);
            clock.setRoomZone(roomId, ZoneId.of("Asia/Seoul"));
            candidates.setProfiles(roomId, List.of(
                    new AssigneeProfile(ME, Set.of(), 300, false),
                    new AssigneeProfile(MATE, Set.of(), 300, false)));
        }
    }

    // ---------------------------------------------------------------------------
    // A099 FOLLOWUP
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("담당자에게 첫 팔로업 질문: 200 Message, followup 기록, 커밋 후 알림 1회, 쓰기 step 기록")
    void firstFollowupSent() throws Exception {
        long taskId = assignedTask(ROOM, MATE);

        String body = send(followup(ROOM, MATE, taskId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roomId").value("1"))
                .andExpect(jsonPath("$.senderKind").value("AGENT"))
                .andExpect(jsonPath("$.senderMemberId").value((Object) null))
                .andExpect(jsonPath("$.kind").value("FOLLOWUP"))
                .andExpect(jsonPath("$.body").value(QUESTION))
                .andExpect(jsonPath("$.traceAvailable").isBoolean())
                .andReturn().getResponse().getContentAsString();

        // openapi Message 의 필드만 나간다(visibility, privateMemberId 같은 내부 필드 금지)
        assertThat(JsonPath.<Map<String, Object>>read(body, "$")).containsOnlyKeys("id", "roomId", "sequence",
                "senderKind", "senderMemberId", "kind", "body", "createdAt", "voteId", "assignmentOfferId",
                "approvalId", "traceAvailable");
        assertThat(count("messages where visibility = 'TEAM' and private_member_id is null")).isOne();
        Map<String, Object> saved = jdbc.queryForMap("select * from followups");
        assertThat(saved.get("member_id")).isEqualTo(MATE);
        assertThat(saved.get("task_id")).isEqualTo(taskId);
        assertThat(saved.get("local_date").toString()).isEqualTo(LocalDate.of(2026, 12, 14).toString());
        assertThat(String.valueOf(saved.get("question_message_id"))).isEqualTo(JsonPath.<String>read(body, "$.id"));
        // 팔로업은 질문받는 사람에게만 알린다. 팀 전체 알림은 가지 않는다
        assertThat(push.memberCalls()).containsExactly(new FakePushPort.MemberCall(ROOM, MATE));
        assertThat(push.teamCalls()).isEmpty();
        assertThat(count("agent_steps where tool_name = 'send_message' and is_write and result_code = 'OK'"))
                .isOne();
    }

    @Test
    @DisplayName("같은 방·같은 사람에게 같은 날 두 번째 질문은 다른 할 일이어도 429이고 메시지·알림이 없다")
    void secondFollowupSameDayRejected() throws Exception {
        long first = assignedTask(ROOM, MATE);
        long second = assignedTask(ROOM, MATE);
        send(followup(ROOM, MATE, first)).andExpect(status().isOk());

        assertError(send(followup(ROOM, MATE, first)), 429, "FOLLOWUP_LIMIT");
        assertError(send(followup(ROOM, MATE, second)), 429, "FOLLOWUP_LIMIT");

        assertThat(count("messages")).isOne();
        assertThat(count("followups")).isOne();
        assertThat(pushCount()).isOne();
        assertThat(count("agent_steps where result_code = 'FOLLOWUP_LIMIT'")).isEqualTo(2);

        // 제한은 사람별·방별이다
        send(followup(ROOM, ME, assignedTask(ROOM, ME))).andExpect(status().isOk());
        send(followup(OTHER_ROOM, MATE, assignedTask(OTHER_ROOM, MATE))).andExpect(status().isOk());
    }

    @Test
    @DisplayName("방 timezone의 자정이 지나면 다시 질문할 수 있다(UTC 날짜가 같아도)")
    void allowedAfterRoomLocalMidnight() throws Exception {
        long taskId = assignedTask(ROOM, MATE);
        // 서울 2026-12-14 23:59
        clock.setRoomNow(ROOM, Instant.parse("2026-12-14T14:59:00Z"));
        send(followup(ROOM, MATE, taskId)).andExpect(status().isOk());
        assertError(send(followup(ROOM, MATE, taskId)), 429, "FOLLOWUP_LIMIT");

        // 서울 2026-12-15 00:00
        clock.setRoomNow(ROOM, Instant.parse("2026-12-14T15:00:00Z"));
        send(followup(ROOM, MATE, taskId)).andExpect(status().isOk());

        assertThat(jdbc.queryForList("select local_date::text from followups order by local_date", String.class))
                .containsExactly("2026-12-14", "2026-12-15");
    }

    @Test
    @DisplayName("같은 사람에게 동시에 2건을 보내면 1건만 200, 나머지는 429")
    void concurrentFollowupsOnlyOnce() throws Exception {
        long taskId = assignedTask(ROOM, MATE);

        List<Integer> statuses = sendConcurrently(List.of(
                followup(ROOM, MATE, taskId), followup(ROOM, MATE, taskId)));

        assertThat(statuses).containsExactlyInAnyOrder(200, 429);
        assertThat(count("messages")).isOne();
        assertThat(count("followups")).isOne();
        assertThat(pushCount()).isOne();
    }

    @Test
    @DisplayName("memberId가 현재 담당자가 아니거나 할 일이 완료·비활성·취소면 409 INVALID_STATE")
    void notAssigneeOrClosedTaskRejected() throws Exception {
        long mine = assignedTask(ROOM, ME);
        long unassigned = createTask(ROOM);
        long done = assignedTask(ROOM, MATE);
        long inactive = assignedTask(ROOM, MATE);
        long cancelled = assignedTask(ROOM, MATE);
        jdbc.update("update tasks set status = 'DONE' where id = ?", done);
        jdbc.update("update tasks set is_active = false where id = ?", inactive);
        jdbc.update("update tasks set status = 'CANCELLED' where id = ?", cancelled);

        for (long taskId : new long[] {mine, unassigned, done, inactive, cancelled}) {
            assertError(send(followup(ROOM, MATE, taskId)), 409, "INVALID_STATE");
        }

        assertThat(count("messages")).isZero();
        assertThat(count("followups")).isZero();
        assertThat(pushCount()).isZero();
    }

    @Test
    @DisplayName("다른 방의 taskId와 없는 taskId는 404")
    void otherRoomTaskNotFound() throws Exception {
        long otherRoomTask = assignedTask(OTHER_ROOM, MATE);

        assertError(send(followup(ROOM, MATE, otherRoomTask)), 404, "RESOURCE_NOT_FOUND");
        assertError(send(followup(ROOM, MATE, 999_999L)), 404, "RESOURCE_NOT_FOUND");

        assertThat(count("messages")).isZero();
        assertThat(count("followups")).isZero();
    }

    // ---------------------------------------------------------------------------
    // A099 입력 규칙, SUMMARY, 순번, 쓰기 한도
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("FOLLOWUP에 memberId·taskId가 빠지거나 SUMMARY에 있으면 400 INVALID_FIELD_COMBINATION")
    void invalidFieldCombinationRejected() throws Exception {
        long taskId = assignedTask(ROOM, MATE);
        for (String missing : new String[] {"memberId", "taskId"}) {
            Map<String, Object> body = followup(ROOM, MATE, taskId);
            body.remove(missing);
            assertError(send(body), 400, "INVALID_FIELD_COMBINATION");
        }
        for (Map.Entry<String, String> extra : Map.of("memberId", String.valueOf(MATE),
                "taskId", String.valueOf(taskId)).entrySet()) {
            Map<String, Object> body = message(ROOM, "SUMMARY");
            body.put(extra.getKey(), extra.getValue());
            assertError(send(body), 400, "INVALID_FIELD_COMBINATION");
        }
        assertThat(count("messages")).isZero();
    }

    @Test
    @DisplayName("도구가 쓸 수 없는 kind, 빈 text, 정의하지 않은 필드는 400 VALIDATION_ERROR")
    void invalidToolInputRejected() throws Exception {
        for (Map.Entry<String, String> change : Map.of("kind", "APPROVAL_CARD", "text", "",
                "visibility", "PRIVATE").entrySet()) {
            Map<String, Object> body = message(ROOM, "SUMMARY");
            body.put(change.getKey(), change.getValue());
            assertError(send(body), 400, "VALIDATION_ERROR");
        }
        assertThat(count("messages")).isZero();
    }

    @Test
    @DisplayName("SUMMARY는 followup 없이 팀 메시지로 저장되고, sequence는 방마다 1부터 증가한다")
    void summarySequencePerRoom() throws Exception {
        send(message(ROOM, "SUMMARY")).andExpect(status().isOk())
                .andExpect(jsonPath("$.kind").value("SUMMARY"))
                .andExpect(jsonPath("$.sequence").value("1"));
        send(message(ROOM, "SUMMARY")).andExpect(jsonPath("$.sequence").value("2"));
        send(message(OTHER_ROOM, "SUMMARY")).andExpect(jsonPath("$.sequence").value("1"));

        assertThat(count("followups")).isZero();
        // SUMMARY는 팀 전체에만 알린다
        assertThat(push.teamCalls()).containsExactly(ROOM, ROOM, OTHER_ROOM);
        assertThat(push.memberCalls()).isEmpty();
    }

    @Test
    @DisplayName("같은 방에 동시에 보내도 모두 저장되고 sequence가 겹치지 않는다")
    void concurrentSendsGetDistinctSequences() throws Exception {
        List<Map<String, Object>> bodies = new java.util.ArrayList<>();
        for (int i = 0; i < 6; i++) {
            bodies.add(message(ROOM, "SUMMARY"));
        }

        assertThat(sendConcurrently(bodies)).containsOnly(200);
        assertThat(jdbc.queryForList("select sequence from messages order by sequence", Long.class))
                .containsExactly(1L, 2L, 3L, 4L, 5L, 6L);
    }

    @Test
    @DisplayName("send_message는 쓰기 도구라 한 실행의 4번째 호출은 429이고 메시지가 남지 않는다")
    void writeBudgetApplies() throws Exception {
        Map<String, Object> body = message(ROOM, "SUMMARY");
        for (int i = 0; i < 3; i++) {
            send(body).andExpect(status().isOk());
        }

        assertError(send(body), 429, "TOOL_BUDGET_EXCEEDED");

        assertThat(count("messages")).isEqualTo(3);
        assertThat(count("agent_steps where tool_name = 'send_message' and is_write")).isEqualTo(3);
    }

    // ---------------------------------------------------------------------------
    // 팀 메시지 생성 규칙
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("팀 메시지는 APPROVAL_CARD·PRIVATE_REPLY 종류로 만들 수 없다")
    void teamMessageRejectsPrivateKinds() {
        for (MessageKind kind : new MessageKind[] {MessageKind.APPROVAL_CARD, MessageKind.PRIVATE_REPLY}) {
            assertThatThrownBy(() -> Message.team(ROOM, 1, SenderKind.AGENT, null, kind, "본문", null, null, null))
                    .as("kind=%s", kind)
                    .isInstanceOf(RuntimeException.class);
        }
    }

    @Test
    @DisplayName("발신자가 MEMBER가 아닌데 senderMemberId가 있으면 거절한다")
    void nonMemberSenderRejectsMemberId() {
        for (SenderKind sender : new SenderKind[] {SenderKind.AGENT, SenderKind.SYSTEM}) {
            assertThatThrownBy(() -> Message.team(ROOM, 1, sender, ME, MessageKind.CHAT, "본문", null, null, null))
                    .as("sender=%s", sender)
                    .isInstanceOf(RuntimeException.class);
        }
    }

    // ---------------------------------------------------------------------------
    // A070 팀 대화 조회
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("팀 대화 조회는 이 방의 TEAM만 최신순으로 주고, 본인 것이어도 PRIVATE은 절대 나오지 않는다")
    void onlyTeamMessagesVisible() throws Exception {
        currentMember.signIn(ROOM, ME, false);
        insert(ROOM, 1, "TEAM", null, "팀 첫째");
        insert(ROOM, 2, "PRIVATE", ME, "내 비공개");
        insert(ROOM, 3, "PRIVATE", MATE, "남의 비공개");
        insert(ROOM, 4, "TEAM", null, "팀 둘째");
        insert(OTHER_ROOM, 1, "TEAM", null, "다른 방");

        // 클라이언트가 비공개 소유자를 넘겨도 무시한다
        String body = list("?privateMemberId=" + MATE)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nextCursor").value((Object) null))
                .andReturn().getResponse().getContentAsString();

        assertThat(JsonPath.<List<String>>read(body, "$.items[*].body")).containsExactly("팀 둘째", "팀 첫째");
        assertThat(JsonPath.<Map<String, Object>>read(body, "$.items[0]")).containsOnlyKeys("id", "roomId",
                "sequence", "senderKind", "senderMemberId", "kind", "body", "createdAt", "voteId",
                "assignmentOfferId", "approvalId", "traceAvailable");
    }

    @Test
    @DisplayName("방 구성원이 아니면 팀 대화 조회는 403")
    void nonMemberCannotList() throws Exception {
        insert(ROOM, 1, "TEAM", null, "팀 첫째");
        currentMember.signIn(OTHER_ROOM, ME, false);

        assertError(list(""), 403, "FORBIDDEN");
    }

    @Test
    @DisplayName("nextCursor로 이어받으면 빠짐·중복 없이 끝까지 읽고 마지막 nextCursor는 null")
    void cursorContinues() throws Exception {
        currentMember.signIn(ROOM, ME, false);
        for (int i = 1; i <= 5; i++) {
            insert(ROOM, i, "TEAM", null, "m" + i);
            // 비공개 행이 사이에 있어도 페이지 크기와 cursor가 흔들리지 않는다
            insert(ROOM, 100 + i, "PRIVATE", MATE, "p" + i);
        }

        List<String> read = new java.util.ArrayList<>();
        String cursor = null;
        for (int page = 0; page < 3; page++) {
            String body = list("?limit=2" + (cursor == null ? "" : "&cursor=" + cursor))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            read.addAll(JsonPath.<List<String>>read(body, "$.items[*].body"));
            cursor = JsonPath.read(body, "$.nextCursor");
            assertThat(cursor == null).isEqualTo(page == 2);
        }

        assertThat(read).containsExactly("m5", "m4", "m3", "m2", "m1");
    }

    @Test
    @DisplayName("limit은 기본 20, 1~100 밖이면 400")
    void limitRules() throws Exception {
        currentMember.signIn(ROOM, ME, false);
        for (int i = 1; i <= 21; i++) {
            insert(ROOM, i, "TEAM", null, "m" + i);
        }

        list("").andExpect(status().isOk()).andExpect(jsonPath("$.items.length()").value(20));
        assertError(list("?limit=0"), 400, "VALIDATION_ERROR");
        assertError(list("?limit=101"), 400, "VALIDATION_ERROR");
    }

    // ---------------------------------------------------------------------------
    // 준비·도우미
    // ---------------------------------------------------------------------------

    private long createTask(long roomId) {
        return creation.createManual(roomId, ME, new NewTaskCommand("발표 자료 만들기", null, DUE, null,
                List.of(), 90, List.of("초안"), List.of(), null));
    }

    private long assignedTask(long roomId, long memberId) {
        long taskId = createTask(roomId);
        assignments.proposeDirect(roomId, taskId, memberId, "테스트 준비", false);
        long offerId = jdbc.queryForObject("select id from task_assignments where task_id = ?", Long.class, taskId);
        assignments.respond(roomId, taskId, offerId, memberId, true, null);
        return taskId;
    }

    private long newRun(long roomId) {
        String key = UUID.randomUUID().toString();
        return jdbc.queryForObject("insert into agent_runs (room_id, trigger_kind, trigger_key, status, visibility, "
                + "checkpoint_thread_id, created_at, updated_at) "
                + "values (?, 'HOURLY', ?, 'RUNNING', 'TEAM', ?, now(), now()) returning id",
                Long.class, roomId, key, "room-" + roomId);
    }

    private Map<String, Object> message(long roomId, String kind) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("roomId", String.valueOf(roomId));
        body.put("runId", String.valueOf(newRun(roomId)));
        body.put("kind", kind);
        body.put("text", QUESTION);
        return body;
    }

    private Map<String, Object> followup(long roomId, long memberId, long taskId) {
        Map<String, Object> body = message(roomId, "FOLLOWUP");
        body.put("memberId", String.valueOf(memberId));
        body.put("taskId", String.valueOf(taskId));
        return body;
    }

    private ResultActions send(Map<String, Object> body) throws Exception {
        return mvc.perform(post("/internal/v1/tools/send_message")
                .header("Authorization", "Bearer " + TOKEN)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    // 여러 요청을 같은 순간에 출발시키고 HTTP 상태를 모은다. 본문(실행 행)은 호출 전에 만들어 둔다
    private List<Integer> sendConcurrently(List<Map<String, Object>> bodies) throws Exception {
        var pool = Executors.newFixedThreadPool(bodies.size());
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> results = bodies.stream()
                    .map(body -> pool.submit(() -> {
                        start.await();
                        return send(body).andReturn().getResponse().getStatus();
                    }))
                    .toList();
            start.countDown();
            List<Integer> statuses = new java.util.ArrayList<>();
            for (Future<Integer> result : results) {
                statuses.add(result.get(30, TimeUnit.SECONDS));
            }
            return statuses;
        } finally {
            pool.shutdownNow();
        }
    }

    // PRIVATE 행을 만드는 유스케이스가 아직 없어 SQL로 직접 넣는다
    private void insert(long roomId, long sequence, String visibility, Long privateMemberId, String body) {
        jdbc.update("insert into messages (room_id, visibility, private_member_id, sender_kind, kind, body, "
                        + "sequence, created_at, updated_at) values (?, ?, ?, 'AGENT', ?, ?, ?, now(), now())",
                roomId, visibility, privateMemberId, "PRIVATE".equals(visibility) ? "PRIVATE_REPLY" : "CHAT",
                body, sequence);
    }

    private ResultActions list(String query) throws Exception {
        return mvc.perform(get("/api/v1/rooms/" + ROOM + "/messages" + query));
    }

    private static void assertError(ResultActions result, int httpStatus, String code) throws Exception {
        result.andExpect(status().is(httpStatus)).andExpect(jsonPath("$.code").value(code));
    }

    private int pushCount() {
        return push.teamCalls().size() + push.memberCalls().size();
    }

    private int count(String tableAndCondition) {
        return jdbc.queryForObject("select count(*) from " + tableAndCondition, Integer.class);
    }
}
