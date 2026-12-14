/*
 * 팀 답장(A071)과 답장 분류 도구(A100)의 수용 기준을 고정하는 통합 테스트(이슈 #28 작업 4).
 * 기준: task-4-brief, API 명세 A071·A100, openapi MessageInput·ReplyClassInput·Message·Task, PRD F-11.
 * 함께 확인: 비공개(PRIVATE) 실행은 팀에 영향을 주는 send_message·save_reply_class를 쓸 수 없다
 *           (고충 내용이 팀에 새는 것을 막는다).
 *
 * 준비 방식:
 *   - 팔로업 질문은 이미 구현된 send_message 도구로 만든다(ask).
 *   - A100 테스트의 "답장"은 A071을 거치지 않고 SQL로 넣는다(seedReply). A071이 깨져도
 *     A100의 실패 원인이 섞이지 않게 하려는 것이다. 두 API의 연결은 별도 테스트 1건이 확인한다.
 * 시각은 방 시계(FakeRoomClockPort)로 고정한다. NOW는 서울 시간 2026-12-14 09:00이다.
 */
package com.teamplemate.conversation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.conversation.port.FakeMemberDisplayNamePort;
import com.teamplemate.conversation.port.FakePushPort;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.task.port.AssigneeCandidatePort.AssigneeProfile;
import com.teamplemate.task.port.FakeAssigneeCandidatePort;
import com.teamplemate.task.service.TaskAssignmentService;
import com.teamplemate.task.service.TaskCreationService;
import com.teamplemate.task.service.TaskCreationService.NewTaskCommand;
import jakarta.servlet.Filter;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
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
@TestPropertySource(properties = "teamplemate.internal.service-token=" + ReplyApiTest.TOKEN)
class ReplyApiTest {

    static final String TOKEN = "test-internal-service-token";

    private static final long ROOM = 1L;
    private static final long OTHER_ROOM = 2L;
    private static final long ME = 10L;
    private static final long MATE = 11L;
    private static final long THIRD = 12L;
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");
    private static final Instant DUE = Instant.parse("2026-12-15T00:00:00Z");
    private static final String TITLE = "발표 자료 만들기";

    private final JsonMapper json = new JsonMapper();
    private final MockMvc mvc;
    private final JdbcTemplate jdbc;
    private final TaskCreationService creation;
    private final TaskAssignmentService assignments;
    private final FakeCurrentMemberPort currentMember;
    private final FakeRoomClockPort clock;
    private final FakeAssigneeCandidatePort candidates;
    private final FakePushPort push;
    private final FakeMemberDisplayNamePort names;

    @Autowired
    ReplyApiTest(WebApplicationContext context, JdbcTemplate jdbc, TaskCreationService creation,
            TaskAssignmentService assignments, FakeCurrentMemberPort currentMember, FakeRoomClockPort clock,
            FakeAssigneeCandidatePort candidates, FakePushPort push, FakeMemberDisplayNamePort names) {
        this.mvc = mockMvcWithFilters(context);
        this.jdbc = jdbc;
        this.creation = creation;
        this.assignments = assignments;
        this.currentMember = currentMember;
        this.clock = clock;
        this.candidates = candidates;
        this.push = push;
        this.names = names;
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
        names.clear();
        for (long roomId : new long[] {ROOM, OTHER_ROOM}) {
            clock.setRoomNow(roomId, NOW);
            clock.setRoomZone(roomId, ZoneId.of("Asia/Seoul"));
            // 후보 목록은 활성 멤버만 담는다(AssigneeCandidatePort 계약). BLOCKED의 연결 대상 확인에도 쓴다
            candidates.setProfiles(roomId, List.of(
                    new AssigneeProfile(ME, Set.of(), 300, false),
                    new AssigneeProfile(MATE, Set.of(), 300, false),
                    new AssigneeProfile(THIRD, Set.of(), 300, false)));
        }
    }

    // ---------------------------------------------------------------------------
    // A071 팀 답장
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("팔로업 대상 본인의 첫 답장: 201 Message, followup에 기록, triggerKey=메시지 ID인 REPLY 실행 1건")
    void firstReplyRecorded() throws Exception {
        long questionId = ask(MATE, assignedTask(ROOM, MATE));
        currentMember.signIn(ROOM, MATE, false);
        push.clear();

        String body = reply(ROOM, replyBody("거의 다 했어요", questionId))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.roomId").value("1"))
                .andExpect(jsonPath("$.senderKind").value("MEMBER"))
                .andExpect(jsonPath("$.senderMemberId").value(String.valueOf(MATE)))
                .andExpect(jsonPath("$.kind").value("CHAT"))
                .andExpect(jsonPath("$.body").value("거의 다 했어요"))
                .andReturn().getResponse().getContentAsString();

        assertThat(JsonPath.<Map<String, Object>>read(body, "$")).containsOnlyKeys("id", "roomId", "sequence",
                "senderKind", "senderMemberId", "kind", "body", "createdAt", "voteId", "assignmentOfferId",
                "approvalId", "traceAvailable");
        long replyId = Long.parseLong(JsonPath.read(body, "$.id"));
        Map<String, Object> saved = jdbc.queryForMap("select * from messages where id = ?", replyId);
        assertThat(saved.get("visibility")).isEqualTo("TEAM");
        assertThat(saved.get("reply_to_id")).isEqualTo(questionId);

        Map<String, Object> followup = jdbc.queryForMap("select * from followups");
        assertThat(followup.get("reply_message_id")).isEqualTo(replyId);
        assertThat(((Timestamp) followup.get("responded_at")).toInstant()).isEqualTo(NOW);
        // 분류는 A100의 일이다. A071은 AI를 부르지 않고 실행만 대기시킨다
        assertThat(followup.get("reply_class")).isNull();
        Map<String, Object> run = jdbc.queryForMap("select * from agent_runs where trigger_kind = 'REPLY'");
        assertThat(run.get("trigger_key")).isEqualTo(String.valueOf(replyId));
        assertThat(run.get("room_id")).isEqualTo(ROOM);
        assertThat(run.get("status")).isEqualTo("QUEUED");
        assertThat(run.get("visibility")).isEqualTo("TEAM");
    }

    @Test
    @DisplayName("답장 대상이 없는 일반 대화는 저장만 하고 agent_runs 0건, followup 기록 없음")
    void plainChatCreatesNoRun() throws Exception {
        long taskId = assignedTask(ROOM, MATE);
        ask(MATE, taskId);
        jdbc.execute("delete from agent_steps");
        jdbc.execute("update messages set agent_run_id = null");
        jdbc.execute("delete from agent_runs");
        currentMember.signIn(ROOM, MATE, false);

        // 팔로업 대상이 보낸 말이라도 replyToMessageId가 없으면 답장으로 치지 않는다
        reply(ROOM, replyBody("점심 먹고 할게요", null)).andExpect(status().isCreated());
        long chatId = jdbc.queryForObject("select max(id) from messages", Long.class);
        // 팔로업이 아닌 메시지에 답하는 것은 누구나 할 수 있고 실행을 만들지 않는다
        currentMember.signIn(ROOM, ME, false);
        reply(ROOM, replyBody("좋아요", chatId)).andExpect(status().isCreated());

        assertThat(count("agent_runs")).isZero();
        assertThat(count("followups where reply_message_id is null and responded_at is null")).isOne();
    }

    @Test
    @DisplayName("같은 팔로업에 두 번째 답장은 메시지만 저장되고 첫 답장 기록과 REPLY 실행 1건이 유지된다")
    void secondReplyKeepsFirst() throws Exception {
        long questionId = ask(MATE, assignedTask(ROOM, MATE));
        currentMember.signIn(ROOM, MATE, false);
        reply(ROOM, replyBody("첫 답장", questionId)).andExpect(status().isCreated());
        long first = jdbc.queryForObject("select reply_message_id from followups", Long.class);

        clock.setRoomNow(ROOM, NOW.plusSeconds(60));
        reply(ROOM, replyBody("덧붙여요", questionId)).andExpect(status().isCreated());

        assertThat(jdbc.queryForObject("select reply_message_id from followups", Long.class)).isEqualTo(first);
        assertThat(count("messages where sender_kind = 'MEMBER'")).isEqualTo(2);
        assertThat(count("agent_runs where trigger_kind = 'REPLY'")).isOne();
    }

    @Test
    @DisplayName("팔로업 질문에는 대상 본인만 답할 수 있다: 남이 답하면 403이고 아무것도 남지 않는다")
    void otherMemberCannotReplyFollowup() throws Exception {
        long questionId = ask(MATE, assignedTask(ROOM, MATE));
        currentMember.signIn(ROOM, ME, true);
        push.clear();

        assertError(reply(ROOM, replyBody("대신 답해요", questionId)), 403, "FORBIDDEN");

        assertThat(count("messages")).isOne();
        assertThat(count("followups where reply_message_id is null")).isOne();
        assertThat(count("agent_runs where trigger_kind = 'REPLY'")).isZero();
        assertThat(pushCount()).isZero();
    }

    @Test
    @DisplayName("replyToMessageId가 없는 메시지·다른 방·1:1 메시지면 404이고 저장하지 않는다")
    void replyTargetMustBeTeamMessageOfRoom() throws Exception {
        long otherRoomMessage = insertMessage(OTHER_ROOM, "TEAM", null, MATE);
        long privateMessage = insertMessage(ROOM, "PRIVATE", MATE, MATE);
        currentMember.signIn(ROOM, MATE, false);

        for (long target : new long[] {999_999L, otherRoomMessage, privateMessage}) {
            assertError(reply(ROOM, replyBody("답", target)), 404, "RESOURCE_NOT_FOUND");
        }

        assertThat(count("messages")).isEqualTo(2);
        assertThat(count("agent_runs")).isZero();
    }

    @Test
    @DisplayName("방 구성원이 아니면 403, 인증하지 않으면 401이고 저장하지 않는다")
    void onlyMemberCanPost() throws Exception {
        currentMember.signIn(ROOM, ME, false);
        assertError(reply(OTHER_ROOM, replyBody("안녕하세요", null)), 403, "FORBIDDEN");
        currentMember.signOut();
        assertError(reply(ROOM, replyBody("안녕하세요", null)), 401, "UNAUTHENTICATED");

        assertThat(count("messages")).isZero();
    }

    @Test
    @DisplayName("빈 text, 정의하지 않은 필드, 숫자가 아닌 replyToMessageId, Idempotency-Key 누락은 400")
    void invalidReplyInputRejected() throws Exception {
        currentMember.signIn(ROOM, ME, false);
        for (Map<String, Object> body : List.<Map<String, Object>>of(
                Map.of("text", ""),
                Map.of("replyToMessageId", "1"),
                Map.of("text", "안녕", "senderMemberId", "11"),
                Map.of("text", "안녕", "replyToMessageId", "abc"))) {
            assertError(reply(ROOM, body), 400, "VALIDATION_ERROR");
        }
        assertError(mvc.perform(post("/api/v1/rooms/" + ROOM + "/messages")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("text", "안녕")))), 400, "VALIDATION_ERROR");

        assertThat(count("messages")).isZero();
    }

    @Test
    @DisplayName("같은 followup에 답장이 동시에 와도 첫 답장만 기록되고 REPLY 실행은 followup당 1건이다")
    void concurrentRepliesRecordOnce() throws Exception {
        // 경합은 한 번으로는 드러나지 않을 수 있어 대상 세 명으로 반복한다
        for (long member : new long[] {ME, MATE, THIRD}) {
            long questionId = ask(member, assignedTask(ROOM, member));
            currentMember.signIn(ROOM, member, false);

            assertThat(replyConcurrently(4, replyBody("동시에 답해요", questionId))).containsOnly(201);

            Map<String, Object> followup = jdbc.queryForMap(
                    "select * from followups where question_message_id = ?", questionId);
            List<String> keys = jdbc.queryForList("select r.trigger_key from agent_runs r "
                    + "join messages m on m.id::text = r.trigger_key "
                    + "where r.trigger_kind = 'REPLY' and m.reply_to_id = ?", String.class, questionId);
            assertThat(keys).containsExactly(String.valueOf(followup.get("reply_message_id")));
        }
        assertThat(count("agent_runs where trigger_kind = 'REPLY'")).isEqualTo(3);
    }

    @Test
    @DisplayName("A071로 남긴 답장을 A100이 분류하면 DONE이 할 일 완료로 이어진다")
    void replyThenClassify() throws Exception {
        long taskId = assignedTask(ROOM, MATE);
        long questionId = ask(MATE, taskId);
        currentMember.signIn(ROOM, MATE, false);
        String body = reply(ROOM, replyBody("다 했어요", questionId))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();

        classify(classification(Long.parseLong(JsonPath.read(body, "$.id")), "DONE"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DONE"));
    }

    // ---------------------------------------------------------------------------
    // A100 save_reply_class
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("DONE: 남은 단계를 모두 완료하고 STEP_CHECKED·COMPLETED 이력을 남기며 Task를 돌려준다")
    void doneCompletesAllSteps() throws Exception {
        long taskId = assignedTask(ROOM, MATE);
        // 첫 단계는 이미 다른 시각에 확인한 상태다. 처음 확인한 기록은 덮지 않아야 한다
        long checkedStep = jdbc.queryForObject(
                "select id from task_steps where task_id = ? order by position limit 1", Long.class, taskId);
        jdbc.update("update task_steps set completed_at = ?, completed_by_member_id = ? where id = ?",
                Timestamp.from(NOW.minusSeconds(3600)), MATE, checkedStep);
        long replyId = seedReply(MATE, taskId);
        push.clear();

        String body = classify(classification(replyId, "DONE"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(String.valueOf(taskId)))
                .andExpect(jsonPath("$.status").value("DONE"))
                .andExpect(jsonPath("$.progressPercent").value(100))
                .andReturn().getResponse().getContentAsString();

        assertThat(JsonPath.<Map<String, Object>>read(body, "$")).containsOnlyKeys("id", "roomId", "title",
                "description", "dueAt", "status", "overdue", "version", "assigneeMemberId", "progressPercent",
                "steps", "rubricItemIds", "milestoneId", "estimatedMinutes", "requiredSkills");
        assertThat(replyClass()).isEqualTo("DONE");
        assertThat(count("task_steps where completed_by_member_id = " + MATE)).isEqualTo(3);
        assertThat(jdbc.queryForObject("select completed_at from task_steps where id = ?", Timestamp.class,
                checkedStep).toInstant()).isEqualTo(NOW.minusSeconds(3600));
        assertThat(count("task_events where kind = 'STEP_CHECKED' and actor_member_id = " + MATE)).isEqualTo(2);
        assertThat(count("task_events where kind = 'COMPLETED' and actor_member_id = " + MATE)).isOne();
        assertThat(count("messages where sender_kind = 'AGENT' and kind <> 'FOLLOWUP'")).isZero();
        assertThat(pushCount()).isZero();
        assertThat(count("agent_steps where tool_name = 'save_reply_class' and is_write and result_code = 'OK'"))
                .isOne();
    }

    @Test
    @DisplayName("같은 분류를 다시 요청하면 200이고 이력·version이 늘지 않는다(DONE 두 번에 이력 1회)")
    void sameClassificationIsIdempotent() throws Exception {
        long taskId = assignedTask(ROOM, MATE);
        long replyId = seedReply(MATE, taskId);
        classify(classification(replyId, "DONE")).andExpect(status().isOk());
        int events = count("task_events");
        int version = jdbc.queryForObject("select version from tasks where id = ?", Integer.class, taskId);

        classify(classification(replyId, "DONE"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DONE"))
                .andExpect(jsonPath("$.version").value(version));

        assertThat(count("task_events")).isEqualTo(events);
        assertThat(count("task_events where kind = 'COMPLETED'")).isOne();
    }

    @Test
    @DisplayName("이미 분류한 답장에 다른 분류를 보내면 409이고 첫 분류와 할 일이 그대로다")
    void differentClassificationRejected() throws Exception {
        long taskId = assignedTask(ROOM, MATE);
        long replyId = seedReply(MATE, taskId);
        classify(classification(replyId, "PROGRESS")).andExpect(status().isOk());

        assertError(classify(classification(replyId, "DONE")), 409, "INVALID_STATE");
        Map<String, Object> blocked = classification(replyId, "BLOCKED");
        blocked.put("connectedMemberId", String.valueOf(THIRD));
        push.clear();
        assertError(classify(blocked), 409, "INVALID_STATE");

        assertThat(replyClass()).isEqualTo("PROGRESS");
        assertThat(count("task_steps where completed_at is not null")).isZero();
        assertThat(count("messages where sender_kind = 'AGENT' and kind <> 'FOLLOWUP'")).isZero();
        assertThat(pushCount()).isZero();
    }

    @Test
    @DisplayName("PROGRESS와 CANNOT은 분류만 기록한다(할 일·메시지·알림 변화 없음)")
    void progressAndCannotOnlyRecorded() throws Exception {
        for (Map.Entry<Long, String> entry : Map.of(MATE, "PROGRESS", ME, "CANNOT").entrySet()) {
            long taskId = assignedTask(ROOM, entry.getKey());
            long replyId = seedReply(entry.getKey(), taskId);
            int messages = count("messages");
            int events = count("task_events");
            push.clear();

            classify(classification(replyId, entry.getValue()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.id").value(String.valueOf(taskId)))
                    .andExpect(jsonPath("$.status").value("TODO"));

            assertThat(jdbc.queryForObject("select reply_class from followups where task_id = ?", String.class,
                    taskId)).isEqualTo(entry.getValue());
            assertThat(count("messages")).isEqualTo(messages);
            assertThat(count("task_events")).isEqualTo(events);
            assertThat(pushCount()).isZero();
        }
    }

    @Test
    @DisplayName("BLOCKED+connectedMemberId: 이름을 붙인 도움 요청 메시지를 남기고 연결 대상에게만 알린다")
    void blockedConnectsHelper() throws Exception {
        // 질문 대상의 이름을 부르면 틀린 것이므로 두 사람 모두 이름을 넣는다
        names.setName(ROOM, MATE, "이영희");
        names.setName(ROOM, THIRD, "김철수");
        long taskId = assignedTask(ROOM, MATE);
        Map<String, Object> body = classification(seedReply(MATE, taskId), "BLOCKED");
        body.put("connectedMemberId", String.valueOf(THIRD));
        push.clear();

        classify(body).andExpect(status().isOk()).andExpect(jsonPath("$.id").value(String.valueOf(taskId)));
        // 같은 요청을 다시 보내도 메시지와 알림은 한 번뿐이다
        classify(body).andExpect(status().isOk());

        assertThat(replyClass()).isEqualTo("BLOCKED");
        assertThat(jdbc.queryForList("select body from messages where visibility = 'TEAM' and sender_kind = 'AGENT' "
                + "and kind <> 'FOLLOWUP'", String.class))
                .containsExactly("김철수님, ‘" + TITLE + "’에 도움이 필요해요");
        assertThat(push.memberCalls()).containsExactly(new FakePushPort.MemberCall(ROOM, THIRD));
        assertThat(push.teamCalls()).isEmpty();
    }

    @Test
    @DisplayName("BLOCKED의 connectedMemberId가 답장한 본인이면 분류만 저장하고 도움 요청을 보내지 않는다")
    void selfHelperSendsNothing() throws Exception {
        long taskId = assignedTask(ROOM, MATE);
        Map<String, Object> body = classification(seedReply(MATE, taskId), "BLOCKED");
        body.put("connectedMemberId", String.valueOf(MATE));
        int messages = count("messages");
        push.clear();

        classify(body).andExpect(status().isOk()).andExpect(jsonPath("$.id").value(String.valueOf(taskId)));

        assertThat(replyClass()).isEqualTo("BLOCKED");
        assertThat(count("messages")).isEqualTo(messages);
        assertThat(pushCount()).isZero();
    }

    @Test
    @DisplayName("BLOCKED에서 연결 대상의 이름을 모르면 접두 없이 보낸다")
    void blockedWithoutName() throws Exception {
        long taskId = assignedTask(ROOM, MATE);
        Map<String, Object> body = classification(seedReply(MATE, taskId), "BLOCKED");
        body.put("connectedMemberId", String.valueOf(THIRD));

        classify(body).andExpect(status().isOk());

        assertThat(jdbc.queryForList("select body from messages where sender_kind = 'AGENT' and kind <> 'FOLLOWUP'",
                String.class)).containsExactly("‘" + TITLE + "’에 도움이 필요해요");
    }

    @Test
    @DisplayName("BLOCKED의 connectedMemberId가 이 방의 활성 멤버가 아니면 거절하고 아무것도 남기지 않는다")
    void inactiveHelperRejected() throws Exception {
        long taskId = assignedTask(ROOM, MATE);
        Map<String, Object> body = classification(seedReply(MATE, taskId), "BLOCKED");
        body.put("connectedMemberId", "99");
        push.clear();

        // 상태 코드는 문서에 정해져 있지 않아 4xx 오류 응답인 것만 고정한다
        classify(body).andExpect(status().is4xxClientError()).andExpect(jsonPath("$.code").exists());

        assertThat(replyClass()).isNull();
        assertThat(count("messages where sender_kind = 'AGENT' and kind <> 'FOLLOWUP'")).isZero();
        assertThat(pushCount()).isZero();
    }

    @Test
    @DisplayName("BLOCKED가 아닌 분류에 connectedMemberId를 보내면 400이고 분류를 저장하지 않는다")
    void helperOnlyForBlocked() throws Exception {
        long taskId = assignedTask(ROOM, MATE);
        long replyId = seedReply(MATE, taskId);
        for (String kind : new String[] {"DONE", "PROGRESS", "CANNOT"}) {
            Map<String, Object> body = classification(replyId, kind);
            body.put("connectedMemberId", String.valueOf(THIRD));
            classify(body).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").exists());
        }

        assertThat(replyClass()).isNull();
        assertThat(count("task_steps where completed_at is not null")).isZero();
    }

    @Test
    @DisplayName("replyMessageId가 이 방의 followup 답장이 아니면 404")
    void notAFollowupReply() throws Exception {
        long taskId = assignedTask(ROOM, MATE);
        long replyId = seedReply(MATE, taskId);
        long questionId = jdbc.queryForObject("select question_message_id from followups", Long.class);
        long plainChat = insertMessage(ROOM, "TEAM", null, MATE);
        // 다른 방의 followup 답장
        long otherReply = seedReply(OTHER_ROOM, MATE, assignedTask(OTHER_ROOM, MATE));

        for (long id : new long[] {999_999L, questionId, plainChat, otherReply}) {
            assertError(classify(classification(id, "DONE")), 404, "RESOURCE_NOT_FOUND");
        }

        assertThat(count("followups where reply_class is not null")).isZero();
        assertThat(count("task_steps where completed_at is not null")).isZero();
        assertThat(replyId).isPositive();
    }

    @Test
    @DisplayName("답장을 보낸 사람이 질문 대상이 아니면 409이고 분류를 저장하지 않는다")
    void senderMustBeAskedMember() throws Exception {
        long taskId = assignedTask(ROOM, MATE);
        long replyId = seedReply(MATE, taskId);
        // A071이 막는 상황이라 데이터를 직접 바꿔 A100의 2차 방어를 확인한다
        jdbc.update("update messages set sender_member_id = ? where id = ?", ME, replyId);

        assertError(classify(classification(replyId, "DONE")), 409, "INVALID_STATE");

        assertThat(replyClass()).isNull();
        assertThat(count("task_steps where completed_at is not null")).isZero();
    }

    @Test
    @DisplayName("DONE인데 답장자가 더는 담당자가 아니면 409이고 분류·단계가 모두 그대로다")
    void doneRejectedWhenNoLongerAssignee() throws Exception {
        long taskId = assignedTask(ROOM, MATE);
        long replyId = seedReply(MATE, taskId);
        // 질문 뒤에 담당자가 바뀐 상황
        jdbc.update("update task_assignments set member_id = ? where task_id = ?", THIRD, taskId);

        assertError(classify(classification(replyId, "DONE")), 409, "INVALID_STATE");

        assertThat(replyClass()).isNull();
        assertThat(count("task_steps where completed_at is not null")).isZero();
        assertThat(count("task_events where kind = 'STEP_CHECKED'")).isZero();
    }

    @Test
    @DisplayName("다른 방의 실행으로 save_reply_class를 부르면 403 INVALID_RUN_CAPABILITY")
    void otherRoomRunRejected() throws Exception {
        long replyId = seedReply(MATE, assignedTask(ROOM, MATE));
        Map<String, Object> body = classification(replyId, "DONE");
        body.put("runId", String.valueOf(newRun(OTHER_ROOM)));

        assertError(classify(body), 403, "INVALID_RUN_CAPABILITY");

        assertThat(replyClass()).isNull();
    }

    @Test
    @DisplayName("save_reply_class의 reasonSummary는 판단 기록에 남는다")
    void reasonSummaryStored() throws Exception {
        Map<String, Object> body = classification(seedReply(MATE, assignedTask(ROOM, MATE)), "PROGRESS");
        body.put("reasonSummary", "진행 중이라는 답장이라 기록만 했습니다.");

        classify(body).andExpect(status().isOk());

        assertThat(jdbc.queryForObject("select reason_summary from agent_steps "
                + "where tool_name = 'save_reply_class'", String.class))
                .isEqualTo("진행 중이라는 답장이라 기록만 했습니다.");
    }

    @Test
    @DisplayName("잘못된 분류, 필수 필드 누락, 모르는 필드, Idempotency-Key 누락은 400")
    void invalidClassifyInputRejected() throws Exception {
        long replyId = seedReply(MATE, assignedTask(ROOM, MATE));
        Map<String, Object> wrongClass = classification(replyId, "MAYBE");
        Map<String, Object> noReply = classification(replyId, "DONE");
        noReply.remove("replyMessageId");
        Map<String, Object> unknown = classification(replyId, "DONE");
        unknown.put("taskId", "1");
        for (Map<String, Object> body : List.of(wrongClass, noReply, unknown)) {
            assertError(classify(body), 400, "VALIDATION_ERROR");
        }
        assertError(mvc.perform(post("/internal/v1/tools/save_reply_class")
                .header("Authorization", "Bearer " + TOKEN)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(classification(replyId, "DONE")))), 400, "VALIDATION_ERROR");

        assertThat(replyClass()).isNull();
    }

    // ---------------------------------------------------------------------------
    // PRIVATE 실행은 팀에 영향을 주는 도구를 쓸 수 없다
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("PRIVATE 실행의 send_message(FOLLOWUP·SUMMARY)는 403이고 메시지·followup·알림이 없다")
    void privateRunCannotSendMessage() throws Exception {
        long taskId = assignedTask(ROOM, MATE);
        // 트리거 종류가 아니라 공개 범위로 막는지 보려고 두 가지 트리거를 쓴다
        for (String trigger : new String[] {"COMPLAINT_BATCH", "REPLY"}) {
            for (String kind : new String[] {"FOLLOWUP", "SUMMARY"}) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("roomId", String.valueOf(ROOM));
                body.put("runId", String.valueOf(newPrivateRun(trigger)));
                body.put("kind", kind);
                body.put("text", "어디까지 됐나요?");
                if (kind.equals("FOLLOWUP")) {
                    body.put("memberId", String.valueOf(MATE));
                    body.put("taskId", String.valueOf(taskId));
                }
                assertError(tool("send_message", body), 403, "INVALID_RUN_CAPABILITY");
            }
        }

        assertThat(count("messages")).isZero();
        assertThat(count("followups")).isZero();
        assertThat(pushCount()).isZero();
    }

    @Test
    @DisplayName("PRIVATE 실행의 save_reply_class는 403이고 분류·할 일·메시지·알림이 그대로다")
    void privateRunCannotSaveReplyClass() throws Exception {
        long replyId = seedReply(MATE, assignedTask(ROOM, MATE));
        int messages = count("messages");
        push.clear();

        for (String kind : new String[] {"DONE", "BLOCKED"}) {
            Map<String, Object> body = classification(replyId, kind);
            body.put("runId", String.valueOf(newPrivateRun("COMPLAINT_BATCH")));
            if (kind.equals("BLOCKED")) {
                body.put("connectedMemberId", String.valueOf(THIRD));
            }
            assertError(classify(body), 403, "INVALID_RUN_CAPABILITY");
        }

        assertThat(replyClass()).isNull();
        assertThat(count("task_steps where completed_at is not null")).isZero();
        assertThat(count("messages")).isEqualTo(messages);
        assertThat(pushCount()).isZero();
    }

    // ---------------------------------------------------------------------------
    // 준비·도우미
    // ---------------------------------------------------------------------------

    // 단계가 3개인 할 일을 만들고 "제안 -> 수락"으로 담당자를 정한다
    private long assignedTask(long roomId, long memberId) {
        long taskId = creation.createManual(roomId, ME, new NewTaskCommand(TITLE, null, DUE, null,
                List.of(), 90, List.of("초안", "검토", "정리"), List.of(), null));
        assignments.proposeDirect(roomId, taskId, memberId, "테스트 준비", false);
        long offerId = jdbc.queryForObject("select id from task_assignments where task_id = ?", Long.class, taskId);
        assignments.respond(roomId, taskId, offerId, memberId, true, null);
        return taskId;
    }

    // send_message 도구로 팔로업 질문을 보내고 질문 메시지 ID를 돌려준다
    private long ask(long memberId, long taskId) throws Exception {
        return ask(ROOM, memberId, taskId);
    }

    private long ask(long roomId, long memberId, long taskId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("roomId", String.valueOf(roomId));
        body.put("runId", String.valueOf(newRun(roomId)));
        body.put("kind", "FOLLOWUP");
        body.put("memberId", String.valueOf(memberId));
        body.put("taskId", String.valueOf(taskId));
        body.put("text", "어디까지 됐나요?");
        String response = tool("send_message", body).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return Long.parseLong(JsonPath.read(response, "$.id"));
    }

    // 질문을 보낸 뒤, 대상이 답장한 상태를 SQL로 만든다. 답장 메시지 ID를 돌려준다
    private long seedReply(long memberId, long taskId) throws Exception {
        return seedReply(ROOM, memberId, taskId);
    }

    private long seedReply(long roomId, long memberId, long taskId) throws Exception {
        long questionId = ask(roomId, memberId, taskId);
        long replyId = insertMessage(roomId, "TEAM", null, memberId);
        jdbc.update("update messages set reply_to_id = ? where id = ?", questionId, replyId);
        jdbc.update("update followups set reply_message_id = ?, responded_at = ? where question_message_id = ?",
                replyId, Timestamp.from(NOW), questionId);
        return replyId;
    }

    // 팀원이 보낸 CHAT 메시지를 직접 넣는다. 순번은 방의 다음 번호를 쓴다
    private long insertMessage(long roomId, String visibility, Long privateMemberId, long senderMemberId) {
        return jdbc.queryForObject("insert into messages (room_id, visibility, private_member_id, sender_member_id, "
                        + "sender_kind, kind, body, sequence, created_at, updated_at) "
                        + "values (?, ?, ?, ?, 'MEMBER', 'CHAT', '답장', "
                        + "(select coalesce(max(sequence), 0) + 1 from messages where room_id = ?), now(), now()) "
                        + "returning id",
                Long.class, roomId, visibility, privateMemberId, senderMemberId, roomId);
    }

    private long newRun(long roomId) {
        return jdbc.queryForObject("insert into agent_runs (room_id, trigger_kind, trigger_key, status, visibility, "
                        + "checkpoint_thread_id, created_at, updated_at) "
                        + "values (?, 'HOURLY', ?, 'RUNNING', 'TEAM', ?, now(), now()) returning id",
                Long.class, roomId, UUID.randomUUID().toString(), "room-" + roomId);
    }

    // ME 소유의 비공개 실행. 비공개 실행을 만드는 유스케이스가 아직 없어 SQL로 넣는다
    private long newPrivateRun(String trigger) {
        return jdbc.queryForObject("insert into agent_runs (room_id, trigger_kind, trigger_key, status, visibility, "
                        + "private_member_id, checkpoint_thread_id, created_at, updated_at) "
                        + "values (?, ?, ?, 'RUNNING', 'PRIVATE', ?, ?, now(), now()) returning id",
                Long.class, ROOM, trigger, UUID.randomUUID().toString(), ME, "room-" + ROOM + "-member-" + ME);
    }

    private static Map<String, Object> replyBody(String text, Long replyToMessageId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("text", text);
        if (replyToMessageId != null) {
            body.put("replyToMessageId", String.valueOf(replyToMessageId));
        }
        return body;
    }

    private Map<String, Object> classification(long replyMessageId, String kind) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("roomId", String.valueOf(ROOM));
        body.put("runId", String.valueOf(newRun(ROOM)));
        body.put("replyMessageId", String.valueOf(replyMessageId));
        body.put("classification", kind);
        return body;
    }

    private ResultActions reply(long roomId, Map<String, Object> body) throws Exception {
        return mvc.perform(post("/api/v1/rooms/" + roomId + "/messages")
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    private ResultActions classify(Map<String, Object> body) throws Exception {
        return tool("save_reply_class", body);
    }

    private ResultActions tool(String name, Map<String, Object> body) throws Exception {
        return mvc.perform(post("/internal/v1/tools/" + name)
                .header("Authorization", "Bearer " + TOKEN)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    // 같은 답장 요청 여러 개를 같은 순간에 출발시키고 HTTP 상태를 모은다
    private List<Integer> replyConcurrently(int count, Map<String, Object> body) throws Exception {
        var pool = Executors.newFixedThreadPool(count);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Integer>> results = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return reply(ROOM, body).andReturn().getResponse().getStatus();
                }));
            }
            start.countDown();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> result : results) {
                statuses.add(result.get(30, TimeUnit.SECONDS));
            }
            return statuses;
        } finally {
            pool.shutdownNow();
        }
    }

    // ROOM의 followup 분류. followup이 하나인 테스트에서만 쓴다
    private String replyClass() {
        return jdbc.queryForObject("select reply_class from followups where room_id = ?", String.class, ROOM);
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
