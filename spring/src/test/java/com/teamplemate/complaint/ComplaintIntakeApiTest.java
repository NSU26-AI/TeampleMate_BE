/*
 * 1:1 대화(A072, A073)와 내 고충 조회(A074, A075)의 수용 기준을 고정하는 통합 테스트(이슈 #30 작업 2).
 * 기준: task-2-brief, API 명세 A072~A075와 1절, openapi MessageInput·Message·MessagePage·Complaint,
 *       PRD F-13, CLAUDE.md 6·7절(타인의 PRIVATE 자원은 404, 원문은 제보자 본인만).
 *
 * 준비 방식:
 *   - 접수는 A073 API로 한다. 분류·검토·승인 뒤의 상태는 아직 만드는 API가 없어 SQL로 넣는다.
 *   - 본문은 모두 시험용 가짜 문장이다. 실제 고충 내용을 넣지 않는다(CLAUDE.md 2절).
 *
 * 404를 확인하는 테스트는 먼저 본인 요청이 성공하는지 확인한다. 주소 자체가 없어도 404가 나오므로,
 * 성공 확인이 없으면 구현 전에도 통과해 버린다.
 */
package com.teamplemate.complaint;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.jayway.jsonpath.JsonPath;
import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.agentrun.service.TriggerType;
import com.teamplemate.conversation.port.FakePushPort;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.port.FakeRoomClockPort;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
@ExtendWith(OutputCaptureExtension.class)
class ComplaintIntakeApiTest {

    private static final long ROOM = 1L;
    private static final long OTHER_ROOM = 2L;
    private static final long ME = 10L;
    private static final long MATE = 11L;
    private static final long OWNER = 12L;
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");

    // 시험용 원문. 로그와 다른 사람의 응답에 나타나면 안 된다
    private static final String RAW = "시험용 원문 secret-raw-complaint-7f3a";
    private static final String RAW_MARKER = "secret-raw-complaint-7f3a";
    private static final String ACK = "접수했어요. 정해진 시간에 기록을 확인한 뒤 알려 드릴게요.";

    private final JsonMapper json = new JsonMapper();
    private final MockMvc mvc;
    private final JdbcTemplate jdbc;
    private final FakeCurrentMemberPort currentMember;
    private final FakeRoomClockPort clock;
    private final FakePushPort push;
    private final AgentRunService runs;

    @Autowired
    ComplaintIntakeApiTest(WebApplicationContext context, JdbcTemplate jdbc, FakeCurrentMemberPort currentMember,
            FakeRoomClockPort clock, FakePushPort push, AgentRunService runs) {
        this.mvc = MockMvcBuilders.webAppContextSetup(context).build();
        this.jdbc = jdbc;
        this.currentMember = currentMember;
        this.clock = clock;
        this.push = push;
        this.runs = runs;
    }

    @BeforeEach
    void reset() {
        jdbc.execute("truncate table proposal_approvals, proposal_reviews, complaints, rule_proposals, followups, "
                + "messages, agent_steps, agent_runs restart identity cascade");
        currentMember.clear();
        clock.clear();
        push.clear();
        for (long roomId : new long[] {ROOM, OTHER_ROOM}) {
            clock.setRoomNow(roomId, NOW);
            clock.setRoomZone(roomId, ZoneId.of("Asia/Seoul"));
        }
    }

    // 저장 실패를 만들려고 건 임시 제약은 다른 테스트에 남지 않게 지운다
    @AfterEach
    void dropTestConstraints() {
        jdbc.execute("alter table messages drop constraint if exists ck_test_intake_message");
        jdbc.execute("alter table complaints drop constraint if exists ck_test_intake_complaint");
    }

    // ---------------------------------------------------------------------------
    // A073 접수
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("접수하면 201 Message, 원문은 본인 PRIVATE 메시지로만 저장되고 RECEIVED 고충 1건이 생긴다")
    void intakeStoresPrivateMessageAndComplaint() throws Exception {
        signIn(ME);

        MockHttpServletResponse response = send(ROOM, Map.of("text", RAW));

        assertThat(response.getStatus()).isEqualTo(201);
        Map<String, Object> body = JsonPath.read(text(response), "$");
        assertThat(body).containsOnlyKeys("id", "roomId", "sequence", "senderKind", "senderMemberId", "kind",
                "body", "createdAt", "voteId", "assignmentOfferId", "approvalId", "traceAvailable");
        assertThat(body).containsEntry("roomId", String.valueOf(ROOM))
                .containsEntry("senderKind", "MEMBER")
                .containsEntry("senderMemberId", String.valueOf(ME))
                .containsEntry("kind", "CHAT")
                .containsEntry("body", RAW)
                .containsEntry("traceAvailable", false);
        long messageId = Long.parseLong((String) body.get("id"));
        Map<String, Object> message = jdbc.queryForMap("select * from messages where id = ?", messageId);
        assertThat(message.get("visibility")).isEqualTo("PRIVATE");
        assertThat(message.get("private_member_id")).isEqualTo(ME);

        Map<String, Object> complaint = jdbc.queryForMap("select * from complaints");
        assertThat(complaint.get("room_id")).isEqualTo(ROOM);
        assertThat(complaint.get("reporter_member_id")).isEqualTo(ME);
        assertThat(complaint.get("source_message_id")).isEqualTo(messageId);
        assertThat(complaint.get("status")).isEqualTo("RECEIVED");
        // 분류는 배치 시각의 일이라 접수 때는 유형과 요약이 없다. 원문을 요약에 복사하지 않는다
        assertThat(complaint.get("category")).isNull();
        assertThat(complaint.get("summary")).isNull();
    }

    @Test
    @DisplayName("접수 확인은 SYSTEM PRIVATE_REPLY 1건으로 본인에게만 간다")
    void intakeAcknowledgedOnlyToReporter() throws Exception {
        signIn(ME);

        assertThat(send(ROOM, Map.of("text", RAW)).getStatus()).isEqualTo(201);

        List<Map<String, Object>> acks = jdbc.queryForList("select * from messages where sender_kind = 'SYSTEM'");
        assertThat(acks).hasSize(1);
        assertThat(acks.getFirst()).containsEntry("kind", "PRIVATE_REPLY")
                .containsEntry("visibility", "PRIVATE")
                .containsEntry("private_member_id", ME)
                .containsEntry("sender_member_id", null)
                .containsEntry("body", ACK);
        assertThat(push.memberCalls()).containsExactly(new FakePushPort.MemberCall(ROOM, ME));
        assertThat(push.teamCalls()).isEmpty();
    }

    @Test
    @DisplayName("spring.web DEBUG 로그를 켜도 A073으로 보낸 고충 원문이 로그에 남지 않는다")
    void debugLogHidesIntakeText(CapturedOutput output) throws Exception {
        signIn(ME);
        String marker = "secret-intake-9c2e";
        // MVC는 DEBUG에서 요청·응답 객체의 toString()을 찍는다. 운영 중 로그 레벨을 올려도 원문이 새면 안 된다
        LoggingSystem logging = LoggingSystem.get(getClass().getClassLoader());
        logging.setLogLevel("org.springframework.web", LogLevel.DEBUG);
        try {
            assertThat(send(ROOM, Map.of("text", marker)).getStatus()).isEqualTo(201);
        } finally {
            // null: 설정 파일의 값으로 되돌린다
            logging.setLogLevel("org.springframework.web", null);
        }

        // 디버그 로그가 실제로 켜졌는지 먼저 확인한다. 꺼져 있으면 아래 검사는 아무것도 확인하지 못한다
        assertThat(output.getAll()).contains("RequestResponseBodyMethodProcessor");
        assertThat(output.getAll()).doesNotContain(marker);
    }

    @Test
    @DisplayName("접수 즉시에는 투표·규칙 제안·에이전트 실행·팀 메시지를 만들지 않는다")
    void intakeDoesNotPublishOrRunAgent() throws Exception {
        signIn(ME);

        assertThat(send(ROOM, Map.of("text", RAW)).getStatus()).isEqualTo(201);

        assertThat(count("messages where visibility = 'TEAM'")).isZero();
        assertThat(count("messages where vote_id is not null or kind = 'VOTE'")).isZero();
        assertThat(count("rule_proposals")).isZero();
        assertThat(count("agent_runs")).isZero();
        assertThat(count("agent_steps")).isZero();
    }

    @Test
    @DisplayName("본인 1:1 메시지에 대한 답장은 저장만 하고 고충과 접수 확인을 새로 만들지 않는다")
    void replyIsNotComplaint() throws Exception {
        signIn(ME);
        String first = sendOk(RAW);
        long ackId = jdbc.queryForObject("select id from messages where sender_kind = 'SYSTEM'", Long.class);
        push.clear();

        // 접수 확인에 대한 답장과 내가 쓴 메시지에 대한 답장
        for (String target : new String[] {String.valueOf(ackId), first}) {
            MockHttpServletResponse response = send(ROOM, Map.of("text", "덧붙여요", "replyToMessageId", target));
            assertThat(response.getStatus()).isEqualTo(201);
        }

        assertThat(count("complaints")).isOne();
        assertThat(count("messages where sender_kind = 'SYSTEM'")).isOne();
        assertThat(count("messages where reply_to_id is not null and visibility = 'PRIVATE'")).isEqualTo(2);
        assertThat(push.memberCalls()).isEmpty();
    }

    @Test
    @DisplayName("replyToMessageId가 본인의 이 방 1:1 메시지가 아니면 404이고 아무것도 저장하지 않는다")
    void replyTargetMustBeOwnPrivateMessage() throws Exception {
        signIn(MATE);
        String matesMessage = sendOk("다른 팀원의 시험용 문장");
        signIn(ME);
        String mine = sendOk(RAW);
        // 본인 것이어도 팀 메시지와 다른 방의 1:1 메시지는 대상이 아니다
        long teamMessage = insertMessage(ROOM, "TEAM", null);
        long otherRoomMessage = insertMessage(OTHER_ROOM, "PRIVATE", ME);
        // 성공 경로가 먼저 동작해야 아래 404가 의미를 가진다
        assertThat(send(ROOM, Map.of("text", "답장", "replyToMessageId", mine)).getStatus()).isEqualTo(201);
        long messages = count("messages");

        for (String target : new String[] {matesMessage, String.valueOf(teamMessage),
                String.valueOf(otherRoomMessage), "999999"}) {
            assertError(send(ROOM, Map.of("text", "답장", "replyToMessageId", target)), 404, "RESOURCE_NOT_FOUND");
        }

        assertThat(count("messages")).isEqualTo(messages);
        assertThat(count("complaints")).isEqualTo(2);
    }

    @Test
    @DisplayName("빈 text, 정의하지 않은 필드, 잘못된 replyToMessageId, Idempotency-Key 누락·공백은 400이고 저장하지 않는다")
    void invalidInputRejected(CapturedOutput output) throws Exception {
        signIn(ME);

        for (Map<String, Object> body : List.<Map<String, Object>>of(
                Map.of("text", ""),
                Map.of("text", "   "),
                Map.of("replyToMessageId", "1"),
                Map.of("text", RAW, "privateMemberId", String.valueOf(MATE)),
                Map.of("text", RAW, "senderKind", "AGENT"),
                Map.of("text", RAW, "replyToMessageId", "abc"),
                Map.of("text", RAW, "replyToMessageId", "0"))) {
            assertError(send(ROOM, body), 400, "VALIDATION_ERROR");
        }
        String valid = json.writeValueAsString(Map.of("text", RAW));
        assertError(perform(post(privateUrl(ROOM)).contentType(MediaType.APPLICATION_JSON).content(valid)),
                400, "VALIDATION_ERROR");
        assertError(perform(post(privateUrl(ROOM)).header("Idempotency-Key", " ")
                .contentType(MediaType.APPLICATION_JSON).content(valid)), 400, "VALIDATION_ERROR");

        assertThat(count("messages")).isZero();
        assertThat(count("complaints")).isZero();
        assertThat(output.getAll()).doesNotContain(RAW_MARKER);
    }

    @Test
    @DisplayName("원문 저장이 DB 오류로 실패해도 응답과 로그에 원문이 남지 않는다")
    void rawTextNotLoggedWhenMessageInsertFails(CapturedOutput output) throws Exception {
        signIn(ME);
        // 원문 행만 거절하는 제약. PostgreSQL은 이때 'Failing row contains (...)'에 원문을 담아 보낸다
        jdbc.execute("alter table messages add constraint ck_test_intake_message "
                + "check (position('" + RAW_MARKER + "' in body) = 0)");

        MockHttpServletResponse response = send(ROOM, Map.of("text", RAW));

        assertError(response, 500, "INTERNAL_ERROR");
        assertThat(text(response)).doesNotContain(RAW_MARKER);
        // DB 오류가 실제로 로그에 찍혔는지 먼저 확인한다(빈 로그로 통과하지 않게)
        assertThat(output.getAll()).contains("ck_test_intake_message");
        assertThat(output.getAll()).doesNotContain("Failing row contains").doesNotContain(RAW_MARKER);
        assertThat(count("messages")).isZero();
        assertThat(count("complaints")).isZero();
    }

    @Test
    @DisplayName("고충 저장이 실패하면 원문 메시지와 접수 확인도 남지 않고 알림이 없으며 로그에 원문이 없다")
    void complaintInsertFailureRollsBackAll(CapturedOutput output) throws Exception {
        signIn(ME);
        jdbc.execute("alter table complaints add constraint ck_test_intake_complaint "
                + "check (status <> 'RECEIVED')");

        MockHttpServletResponse response = send(ROOM, Map.of("text", RAW));

        assertError(response, 500, "INTERNAL_ERROR");
        assertThat(output.getAll()).contains("ck_test_intake_complaint");
        assertThat(output.getAll()).doesNotContain("Failing row contains").doesNotContain(RAW_MARKER);
        assertThat(count("messages")).isZero();
        assertThat(count("complaints")).isZero();
        assertThat(push.memberCalls()).isEmpty();
        assertThat(push.teamCalls()).isEmpty();
    }

    @Test
    @DisplayName("정상 접수에서도 원문은 로그에 남지 않는다")
    void rawTextNotLoggedOnSuccess(CapturedOutput output) throws Exception {
        signIn(ME);

        sendOk(RAW);

        assertThat(output.getAll()).doesNotContain(RAW_MARKER);
    }

    // ---------------------------------------------------------------------------
    // A072 내 1:1 대화, A070 팀 대화
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("A072는 내 1:1 메시지를 최신순으로 cursor·limit에 따라 돌려준다")
    void myPrivateMessagesPaged() throws Exception {
        signIn(ME);
        sendOk("첫 번째 시험 문장");
        sendOk("두 번째 시험 문장");
        insertMessage(ROOM, "TEAM", null);

        MockHttpServletResponse first = perform(get(privateUrl(ROOM)).param("limit", "3"));

        assertThat(first.getStatus()).isEqualTo(200);
        assertThat(JsonPath.<Map<String, Object>>read(text(first), "$")).containsOnlyKeys("items", "nextCursor");
        assertThat(JsonPath.<List<String>>read(text(first), "$.items[*].body"))
                .containsExactly(ACK, "두 번째 시험 문장", ACK);
        String cursor = JsonPath.read(text(first), "$.nextCursor");
        assertThat(cursor).isNotNull();
        // cursor는 팀 순번이 아니라 본인 1:1의 순번이다(접수 2회 = 원문·확인 4건)
        assertThat(JsonPath.<List<String>>read(text(first), "$.items[*].sequence")).containsExactly("4", "3", "2");
        assertThat(cursor).isEqualTo("2");

        MockHttpServletResponse second = perform(get(privateUrl(ROOM)).param("limit", "3").param("cursor", cursor));

        assertThat(second.getStatus()).isEqualTo(200);
        assertThat(JsonPath.<List<String>>read(text(second), "$.items[*].body")).containsExactly("첫 번째 시험 문장");
        assertThat(JsonPath.<String>read(text(second), "$.nextCursor")).isNull();
    }

    // 본인의 비공개 실행이 만든 1:1 메시지에서는 판단 기록 보기 버튼이 보여야 한다. 팀 목록은 별도 규칙(A070)이 막는다
    @Test
    @DisplayName("A072는 본인 PRIVATE 실행이 만든 메시지에 traceAvailable=true를 주고, 실행이 없는 메시지는 false다")
    void myPrivateMessagesShowTraceButton() throws Exception {
        signIn(ME);
        sendOk("시험 문장");
        long run = runs.startPrivate(ROOM, TriggerType.COMPLAINT_BATCH, "trace-button", ME);
        jdbc.update("insert into messages (room_id, sequence, visibility, private_member_id, sender_kind, kind, "
                + "body, agent_run_id, created_at, updated_at) values (?, "
                + "(select coalesce(max(sequence), 0) + 1 from messages where room_id = ? and visibility = 'PRIVATE' "
                + "and private_member_id = ?), 'PRIVATE', ?, 'AGENT', 'PRIVATE_REPLY', '실행 답장', ?, now(), now())",
                ROOM, ROOM, ME, ME, run);

        MockHttpServletResponse response = perform(get(privateUrl(ROOM)));

        assertThat(JsonPath.<List<String>>read(text(response), "$.items[*].body"))
                .startsWith("실행 답장");
        assertThat(JsonPath.<List<Boolean>>read(text(response), "$.items[*].traceAvailable"))
                .startsWith(true).contains(false);
    }

    @Test
    @DisplayName("A072는 잘못된 limit·cursor를 400으로 거절한다")
    void invalidPagingRejected() throws Exception {
        signIn(ME);

        assertError(perform(get(privateUrl(ROOM)).param("limit", "0")), 400, "VALIDATION_ERROR");
        assertError(perform(get(privateUrl(ROOM)).param("limit", "101")), 400, "VALIDATION_ERROR");
        assertError(perform(get(privateUrl(ROOM)).param("cursor", "abc")), 400, "VALIDATION_ERROR");
    }

    @Test
    @DisplayName("다른 팀원(방장 포함)과 다른 방의 A072에는 내 1:1 메시지가 나오지 않는다")
    void othersCannotSeeMyPrivateMessages() throws Exception {
        signIn(ME);
        sendOk(RAW);
        assertThat(JsonPath.<List<?>>read(text(perform(get(privateUrl(ROOM)))), "$.items")).hasSize(2);

        for (long member : new long[] {MATE, OWNER}) {
            currentMember.signIn(ROOM, member, member == OWNER);
            MockHttpServletResponse response = perform(get(privateUrl(ROOM)));
            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(JsonPath.<List<?>>read(text(response), "$.items")).isEmpty();
        }
        currentMember.signIn(OTHER_ROOM, ME, false);
        assertThat(JsonPath.<List<?>>read(text(perform(get(privateUrl(OTHER_ROOM)))), "$.items")).isEmpty();
    }

    @Test
    @DisplayName("A070 팀 대화에는 PRIVATE 원문과 접수 확인이 본인에게도 나오지 않는다")
    void teamListExcludesPrivate() throws Exception {
        signIn(ME);
        sendOk(RAW);

        for (long member : new long[] {ME, MATE, OWNER}) {
            currentMember.signIn(ROOM, member, member == OWNER);
            MockHttpServletResponse response = perform(get("/api/v1/rooms/" + ROOM + "/messages"));
            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(JsonPath.<List<?>>read(text(response), "$.items")).isEmpty();
        }
    }

    // ---------------------------------------------------------------------------
    // A074, A075 내 고충
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("A074는 내 고충만 최신순 배열로 돌려주고, 분류 전 category는 UNCLASSIFIED이며 원문이 없다")
    void myComplaintsOnly() throws Exception {
        signIn(MATE);
        sendOk("다른 팀원의 시험용 문장");
        signIn(ME);
        sendOk(RAW);
        sendOk("두 번째 시험 문장");

        MockHttpServletResponse response = perform(get(complaintsUrl(ROOM)));

        assertThat(response.getStatus()).isEqualTo(200);
        List<Map<String, Object>> items = JsonPath.read(text(response), "$");
        assertThat(items).hasSize(2);
        List<Long> mine = jdbc.queryForList(
                "select id from complaints where reporter_member_id = ? order by id desc", Long.class, ME);
        assertThat(items).extracting(item -> item.get("id"))
                .containsExactlyElementsOf(mine.stream().map(String::valueOf).toList());
        for (Map<String, Object> item : items) {
            assertThat(item).containsOnlyKeys("id", "category", "status", "mySummary", "approvalId",
                    "resultVoteId", "nextCheckAt");
            assertThat(item).containsEntry("category", "UNCLASSIFIED")
                    .containsEntry("status", "RECEIVED")
                    .containsEntry("mySummary", null)
                    .containsEntry("approvalId", null)
                    .containsEntry("resultVoteId", null)
                    .containsEntry("nextCheckAt", null);
        }
        assertThat(text(response)).doesNotContain(RAW_MARKER);
    }

    @Test
    @DisplayName("고충이 없는 팀원과 다른 방의 A074는 빈 배열이다")
    void othersGetEmptyList() throws Exception {
        signIn(ME);
        sendOk(RAW);

        currentMember.signIn(ROOM, OWNER, true);
        MockHttpServletResponse owner = perform(get(complaintsUrl(ROOM)));
        assertThat(owner.getStatus()).isEqualTo(200);
        assertThat(JsonPath.<List<?>>read(text(owner), "$")).isEmpty();

        currentMember.signIn(OTHER_ROOM, ME, false);
        assertThat(JsonPath.<List<?>>read(text(perform(get(complaintsUrl(OTHER_ROOM)))), "$")).isEmpty();
    }

    @Test
    @DisplayName("A075는 본인에게만 200이고, 다른 팀원·방장·다른 방·없는 ID는 404다")
    void complaintDetailOnlyForReporter() throws Exception {
        signIn(ME);
        sendOk(RAW);
        long id = jdbc.queryForObject("select id from complaints", Long.class);

        MockHttpServletResponse mine = perform(get(complaintsUrl(ROOM) + "/" + id));
        assertThat(mine.getStatus()).isEqualTo(200);
        assertThat(JsonPath.<String>read(text(mine), "$.id")).isEqualTo(String.valueOf(id));

        for (long member : new long[] {MATE, OWNER}) {
            currentMember.signIn(ROOM, member, member == OWNER);
            assertError(perform(get(complaintsUrl(ROOM) + "/" + id)), 404, "RESOURCE_NOT_FOUND");
        }
        currentMember.signIn(OTHER_ROOM, ME, false);
        assertError(perform(get(complaintsUrl(OTHER_ROOM) + "/" + id)), 404, "RESOURCE_NOT_FOUND");
        signIn(ME);
        assertError(perform(get(complaintsUrl(ROOM) + "/999999")), 404, "RESOURCE_NOT_FOUND");
    }

    @Test
    @DisplayName("A075는 분류 유형, 요약(mySummary), offset이 있는 nextCheckAt을 돌려준다")
    void classifiedComplaintFields() throws Exception {
        signIn(ME);
        sendOk(RAW);
        long id = jdbc.queryForObject("select id from complaints", Long.class);
        Instant nextCheckAt = NOW.plusSeconds(86_400);
        jdbc.update("update complaints set category = 'DELAY', summary = ?, status = 'UNVERIFIED', "
                + "next_check_at = ? where id = ?", "할 일 지연에 대한 고충", Timestamp.from(nextCheckAt), id);

        MockHttpServletResponse response = perform(get(complaintsUrl(ROOM) + "/" + id));

        assertThat(response.getStatus()).isEqualTo(200);
        Map<String, Object> body = JsonPath.read(text(response), "$");
        assertThat(body).containsEntry("category", "DELAY")
                .containsEntry("status", "UNVERIFIED")
                .containsEntry("mySummary", "할 일 지연에 대한 고충");
        assertThat(OffsetDateTime.parse((String) body.get("nextCheckAt")).toInstant()).isEqualTo(nextCheckAt);
    }

    @Test
    @DisplayName("승인 대기 중이면 approvalId를, 게시된 뒤에는 resultVoteId를 문자열로 돌려준다")
    void approvalAndVoteIds() throws Exception {
        signIn(ME);
        sendOk(RAW);
        long id = jdbc.queryForObject("select id from complaints", Long.class);
        long approvalId = seedPendingApproval(id);

        MockHttpServletResponse waiting = perform(get(complaintsUrl(ROOM) + "/" + id));
        assertThat(waiting.getStatus()).isEqualTo(200);
        assertThat(JsonPath.<String>read(text(waiting), "$.approvalId")).isEqualTo(String.valueOf(approvalId));
        assertThat(JsonPath.<String>read(text(waiting), "$.resultVoteId")).isNull();

        jdbc.update("update rule_proposals set status = 'PUBLISHED', published_vote_id = 77");
        jdbc.update("update proposal_approvals set status = 'APPROVED'");
        jdbc.update("update complaints set status = 'PUBLISHED'");

        MockHttpServletResponse published = perform(get(complaintsUrl(ROOM) + "/" + id));
        assertThat(JsonPath.<String>read(text(published), "$.resultVoteId")).isEqualTo("77");
    }

    // ---------------------------------------------------------------------------
    // 방 구성원 확인
    // ---------------------------------------------------------------------------

    @Test
    @DisplayName("A072~A075는 방 구성원이 아니면 403, 인증하지 않으면 401이고 저장하지 않는다")
    void onlyRoomMember() throws Exception {
        signIn(ME);
        for (MockHttpServletRequestBuilder request : allRequests(OTHER_ROOM)) {
            assertError(perform(request), 403, "FORBIDDEN");
        }
        currentMember.signOut();
        for (MockHttpServletRequestBuilder request : allRequests(ROOM)) {
            assertError(perform(request), 401, "UNAUTHENTICATED");
        }
        assertThat(count("messages")).isZero();
        assertThat(count("complaints")).isZero();
    }

    // ---------------------------------------------------------------------------
    // 도우미
    // ---------------------------------------------------------------------------

    private List<MockHttpServletRequestBuilder> allRequests(long roomId) {
        return List.of(
                get(privateUrl(roomId)),
                post(privateUrl(roomId)).header("Idempotency-Key", "key-auth")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("text", RAW))),
                get(complaintsUrl(roomId)),
                get(complaintsUrl(roomId) + "/1"));
    }

    private static String privateUrl(long roomId) {
        return "/api/v1/rooms/" + roomId + "/private-messages/me";
    }

    private static String complaintsUrl(long roomId) {
        return "/api/v1/rooms/" + roomId + "/complaints/me";
    }

    private void signIn(long memberId) {
        currentMember.signIn(ROOM, memberId, false);
    }

    private MockHttpServletResponse perform(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request).andReturn().getResponse();
    }

    private MockHttpServletResponse send(long roomId, Map<String, Object> body) throws Exception {
        return perform(post(privateUrl(roomId))
                .header("Idempotency-Key", "key-" + System.nanoTime())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    // 지금 로그인한 팀원이 ROOM에 접수하고, 저장된 메시지 ID를 돌려준다
    private String sendOk(String message) throws Exception {
        MockHttpServletResponse response = send(ROOM, Map.of("text", message));
        assertThat(response.getStatus()).isEqualTo(201);
        return JsonPath.read(text(response), "$.id");
    }

    private static String text(MockHttpServletResponse response) throws Exception {
        return response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static void assertError(MockHttpServletResponse response, int status, String code) throws Exception {
        assertThat(response.getStatus()).isEqualTo(status);
        assertThat(JsonPath.<String>read(text(response), "$.code")).isEqualTo(code);
    }

    private long count(String fromAndWhere) {
        return jdbc.queryForObject("select count(*) from " + fromAndWhere, Long.class);
    }

    // API를 거치지 않고 메시지를 넣는다. 순번은 다른 메시지와 겹치지 않게 뒤에서 잡는다
    private long insertMessage(long roomId, String visibility, Long ownerMemberId) {
        return jdbc.queryForObject("insert into messages (room_id, sequence, visibility, private_member_id, "
                + "sender_member_id, sender_kind, kind, body, created_at, updated_at) "
                + "values (?, (select coalesce(max(sequence), 0) + 1 from messages where room_id = ?), ?, ?, ?, "
                + "'MEMBER', 'CHAT', '시험 메시지', now(), now()) returning id",
                Long.class, roomId, roomId, visibility, ownerMemberId, ME);
    }

    // 고충에 규칙 제안과 승인 대기를 붙인다. 만드는 API는 뒤 작업이라 SQL로 넣는다
    private long seedPendingApproval(long complaintId) {
        long runId = jdbc.queryForObject("insert into agent_runs (room_id, trigger_kind, trigger_key, status, "
                + "visibility, private_member_id, checkpoint_thread_id, created_at, updated_at) "
                + "values (?, 'COMPLAINT_BATCH', ?, 'INTERRUPTED', 'PRIVATE', ?, 'test-thread', now(), now()) "
                + "returning id", Long.class, ROOM, "complaint-" + complaintId, ME);
        long proposalId = jdbc.queryForObject("insert into rule_proposals (room_id, source, complaint_id, "
                + "agent_run_id, version, text, options, content_hash, status, evidence_snapshot, created_at, "
                + "updated_at) values (?, 'COMPLAINT', ?, ?, 1, '시험 규칙', '[\"가\",\"나\"]'::jsonb, repeat('a', 64), "
                + "'AWAITING_APPROVAL', '{}'::jsonb, now(), now()) returning id",
                Long.class, ROOM, complaintId, runId);
        jdbc.update("update complaints set status = 'AWAITING_APPROVAL', category = 'DELAY', rule_proposal_id = ? "
                + "where id = ?", proposalId, complaintId);
        return jdbc.queryForObject("insert into proposal_approvals (proposal_id, proposal_version, content_hash, "
                + "reporter_member_id, status, expires_at, created_at, updated_at) "
                + "values (?, 1, repeat('a', 64), ?, 'PENDING', ?, now(), now()) returning id",
                Long.class, proposalId, ME, Timestamp.from(NOW.plusSeconds(86_400)));
    }
}
