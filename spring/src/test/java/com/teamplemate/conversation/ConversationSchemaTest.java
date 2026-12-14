/*
 * 메시지·팔로업·에이전트 실행 테이블(V..__b_conversation_agentrun_tables.sql)과 엔티티의 불변식을 고정하는 통합 테스트.
 * 막으려는 문제: 서비스 코드에 빈틈이 있어도 같은 사람에게 하루에 두 번 팔로업이 저장되는 것,
 * 같은 사건으로 에이전트가 두 번 실행되는 것, 1:1(PRIVATE) 메시지가 주인 없이 저장되거나
 * 팀 메시지에 개인 소유자가 붙는 것(ERD 3절, CLAUDE.md 7절, 이슈 #28 Task 1).
 *
 * 제약 검사는 엔티티를 거치지 않고 SQL로 직접 넣는다. DB가 스스로 막는지 확인해야 하기 때문이다.
 * 방과 팀원 ID는 아무 숫자나 쓴다. A 도메인 테이블에는 FK를 걸지 않으므로 성공해야 한다.
 * 뒤쪽의 엔티티 테스트는 팩토리·전이 메서드를 부르고 저장한 뒤, 저장된 컬럼 값을 SQL로 읽어 확인한다.
 * 컨테이너 DB는 테스트끼리 함께 쓰므로, 테스트마다 새 방 ID를 써서 UNIQUE가 서로 부딪히지 않게 한다.
 */
package com.teamplemate.conversation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.agentrun.entity.AgentRun;
import com.teamplemate.agentrun.entity.AgentStep;
import com.teamplemate.agentrun.entity.RunVisibility;
import com.teamplemate.agentrun.repository.AgentRunRepository;
import com.teamplemate.agentrun.repository.AgentStepRepository;
import com.teamplemate.agentrun.service.TriggerType;
import com.teamplemate.conversation.entity.Followup;
import com.teamplemate.conversation.entity.Message;
import com.teamplemate.conversation.entity.MessageKind;
import com.teamplemate.conversation.entity.ReplyClass;
import com.teamplemate.conversation.entity.SenderKind;
import com.teamplemate.conversation.repository.FollowupRepository;
import com.teamplemate.conversation.repository.MessageRepository;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
@Import(PostgresTestConfig.class)
class ConversationSchemaTest {

    /** 테스트마다 다른 방 ID. 다른 테스트 클래스가 쓰는 작은 번호와 겹치지 않게 큰 값에서 시작한다. */
    private static final AtomicLong ROOM_IDS = new AtomicLong(28_000);
    private static final long MEMBER_ID = 10L;
    /** 어떤 테이블에도 없는 ID. FK 위반을 확인할 때 쓴다. */
    private static final long MISSING_ID = Long.MAX_VALUE;
    /** 업무 규칙에 쓰는 시각은 호출자가 넘기므로 고정값을 쓴다. */
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");

    private final JdbcTemplate jdbc;
    private final MessageRepository messages;
    private final FollowupRepository followups;
    private final AgentRunRepository runs;
    private final AgentStepRepository steps;

    @Autowired
    ConversationSchemaTest(JdbcTemplate jdbc, MessageRepository messages, FollowupRepository followups,
            AgentRunRepository runs, AgentStepRepository steps) {
        this.jdbc = jdbc;
        this.messages = messages;
        this.followups = followups;
        this.runs = runs;
        this.steps = steps;
    }

    // ---------------------------------------------------------------- followups

    @Test
    @DisplayName("팔로업은 같은 방, 같은 사람에게 하루 1회만 저장된다(uq_followups)")
    void oneFollowupPerMemberPerDay() {
        long roomId = newRoom();
        long taskId = insertTask(roomId);
        insertFollowup(roomId, MEMBER_ID, "2026-12-14", taskId, insertMessage(roomId, 1));
        long secondQuestion = insertMessage(roomId, 2);

        // 업무와 질문 메시지가 달라도 같은 날이면 거절해야 한다
        assertThatThrownBy(() -> insertFollowup(roomId, MEMBER_ID, "2026-12-14", insertTask(roomId), secondQuestion))
                .isInstanceOf(DuplicateKeyException.class)
                .hasMessageContaining("uq_followups");
    }

    @Test
    @DisplayName("팔로업 제한은 다른 날, 다른 사람, 다른 방에는 걸리지 않는다")
    void followupLimitIsPerRoomMemberAndDate() {
        long roomId = newRoom();
        long otherRoomId = newRoom();
        long taskId = insertTask(roomId);
        insertFollowup(roomId, MEMBER_ID, "2026-12-14", taskId, insertMessage(roomId, 1));

        assertThatCode(() -> {
            insertFollowup(roomId, MEMBER_ID, "2026-12-15", taskId, insertMessage(roomId, 2));
            insertFollowup(roomId, MEMBER_ID + 1, "2026-12-14", taskId, insertMessage(roomId, 3));
            insertFollowup(otherRoomId, MEMBER_ID, "2026-12-14", insertTask(otherRoomId),
                    insertMessage(otherRoomId, 1));
        }).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("팔로업은 있는 업무와 있는 메시지만 가리킨다(task, question, reply FK)")
    void followupReferencesAreForeignKeys() {
        long roomId = newRoom();
        long taskId = insertTask(roomId);
        long questionId = insertMessage(roomId, 1);

        assertForeignKeyViolation(() -> insertFollowup(roomId, 1L, "2026-12-14", MISSING_ID, questionId));
        assertForeignKeyViolation(() -> insertFollowup(roomId, 2L, "2026-12-14", taskId, MISSING_ID));
        long followupId = insertFollowup(roomId, 3L, "2026-12-14", taskId, questionId);
        assertForeignKeyViolation(() -> jdbc.update(
                "update followups set reply_message_id = ? where id = ?", MISSING_ID, followupId));
    }

    @Test
    @DisplayName("상태값은 CHECK: 답장 분류는 DONE, PROGRESS, BLOCKED, CANNOT만")
    void replyClassIsChecked() {
        long roomId = newRoom();
        long followupId = insertFollowup(roomId, MEMBER_ID, "2026-12-14", insertTask(roomId),
                insertMessage(roomId, 1));

        for (String replyClass : new String[] {"DONE", "PROGRESS", "BLOCKED", "CANNOT"}) {
            assertThatCode(() -> updateReplyClass(followupId, replyClass)).doesNotThrowAnyException();
        }
        assertCheckViolation(() -> updateReplyClass(followupId, "LATER"));
    }

    // ---------------------------------------------------------------- messages

    @Test
    @DisplayName("팀 메시지 순번은 방 안에서 겹치지 않는다(room_id + sequence)")
    void teamMessageSequenceIsUniqueInRoom() {
        long roomId = newRoom();
        insertMessage(roomId, 1);

        assertThatThrownBy(() -> insertMessage(roomId, 1)).isInstanceOf(DuplicateKeyException.class);
        // 다른 방의 같은 순번은 다른 메시지다
        assertThatCode(() -> insertMessage(newRoom(), 1)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("1:1 메시지 순번은 (방, 주인)마다 유일하고, 팀 순번과는 겹쳐도 된다")
    void privateSequenceIsUniquePerOwner() {
        long roomId = newRoom();
        insertMessage(roomId, 1, "PRIVATE", MEMBER_ID, "MEMBER", "CHAT");

        assertThatThrownBy(() -> insertMessage(roomId, 1, "PRIVATE", MEMBER_ID, "MEMBER", "CHAT"))
                .isInstanceOf(DuplicateKeyException.class);
        // 다른 주인과 팀 메시지는 같은 번호를 써도 된다
        assertThatCode(() -> insertMessage(roomId, 1, "PRIVATE", MEMBER_ID + 1, "MEMBER", "CHAT"))
                .doesNotThrowAnyException();
        assertThatCode(() -> insertMessage(roomId, 1)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("PRIVATE 메시지는 private_member_id가 필수다(CHECK)")
    void privateMessageRequiresOwner() {
        long roomId = newRoom();

        assertCheckViolation(() -> insertMessage(roomId, 1, "PRIVATE", null, "MEMBER", "CHAT"));
        assertThatCode(() -> insertMessage(roomId, 2, "PRIVATE", MEMBER_ID, "MEMBER", "CHAT"))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("TEAM 메시지는 private_member_id가 NULL이어야 한다(CHECK)")
    void teamMessageHasNoOwner() {
        long roomId = newRoom();

        assertCheckViolation(() -> insertMessage(roomId, 1, "TEAM", MEMBER_ID, "MEMBER", "CHAT"));
        assertThatCode(() -> insertMessage(roomId, 2, "TEAM", null, "MEMBER", "CHAT"))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("상태값은 CHECK: 메시지 visibility, sender_kind, kind")
    void messageValuesAreChecked() {
        long roomId = newRoom();
        AtomicLong sequence = new AtomicLong();

        for (String sender : new String[] {"MEMBER", "AGENT", "SYSTEM"}) {
            assertThatCode(() -> insertMessage(roomId, sequence.incrementAndGet(), "TEAM", null, sender, "CHAT"))
                    .doesNotThrowAnyException();
        }
        for (String kind : new String[] {
                "CHAT", "FOLLOWUP", "ASSIGNMENT", "VOTE", "APPROVAL_CARD", "SUMMARY", "PRIVATE_REPLY"}) {
            assertThatCode(() -> insertMessage(roomId, sequence.incrementAndGet(), "TEAM", null, "AGENT", kind))
                    .doesNotThrowAnyException();
        }
        assertCheckViolation(() -> insertMessage(roomId, 100, "PUBLIC", null, "MEMBER", "CHAT"));
        assertCheckViolation(() -> insertMessage(roomId, 101, "TEAM", null, "BOT", "CHAT"));
        assertCheckViolation(() -> insertMessage(roomId, 102, "TEAM", null, "MEMBER", "NOTICE"));
    }

    @Test
    @DisplayName("메시지의 reply_to_id, agent_run_id, assignment_offer_id는 있는 행만 가리킨다(FK)")
    void messageReferencesAreForeignKeys() {
        long roomId = newRoom();
        long messageId = insertMessage(roomId, 1);

        for (String column : new String[] {"reply_to_id", "agent_run_id", "assignment_offer_id"}) {
            assertForeignKeyViolation(() -> jdbc.update(
                    "update messages set " + column + " = ? where id = ?", MISSING_ID, messageId));
        }
    }

    @Test
    @DisplayName("투표(A 도메인)와 방·팀원 ID에는 FK를 걸지 않는다")
    void externalReferencesHaveNoForeignKey() {
        long roomId = newRoom();
        long teamMessageId = insertMessage(roomId, 1);

        assertThatCode(() -> jdbc.update("update messages set vote_id = ?, sender_member_id = ? where id = ?",
                MISSING_ID, MISSING_ID, teamMessageId))
                .doesNotThrowAnyException();
    }

    // 승인 카드는 제보자 본인에게만 보여야 한다. 팀 메시지에 붙으면 누가 제보했는지 드러날 수 있다
    @Test
    @DisplayName("TEAM 메시지에는 approval_id를 넣을 수 없다(CHECK)")
    void teamMessageHasNoApproval() {
        long messageId = insertMessage(newRoom(), 1);

        assertCheckViolation(() -> jdbc.update("update messages set approval_id = 1 where id = ?", messageId));
    }

    // ---------------------------------------------------------------- agent_runs, agent_steps

    @Test
    @DisplayName("같은 사건은 한 번만 실행된다(room_id + trigger_kind + trigger_key)")
    void agentRunTriggerIsUnique() {
        long roomId = newRoom();
        insertRun(roomId, "REPLY", "message-1");

        assertThatThrownBy(() -> insertRun(roomId, "REPLY", "message-1"))
                .isInstanceOf(DuplicateKeyException.class);
        // 방, 트리거 종류, 키 중 하나라도 다르면 다른 사건이다
        assertThatCode(() -> {
            insertRun(roomId, "REPLY", "message-2");
            insertRun(roomId, "HOURLY", "message-1");
            insertRun(newRoom(), "REPLY", "message-1");
        }).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("한 실행 안에서 도구 호출 순번은 겹치지 않는다(run_id + sequence)")
    void agentStepSequenceIsUniqueInRun() {
        long roomId = newRoom();
        long runId = insertRun(roomId, "REPLY", newKey());
        insertStep(runId, 1);

        assertThatThrownBy(() -> insertStep(runId, 1)).isInstanceOf(DuplicateKeyException.class);
        assertThatCode(() -> {
            insertStep(runId, 2);
            insertStep(insertRun(roomId, "REPLY", newKey()), 1);
        }).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("없는 실행의 도구 호출 기록은 저장할 수 없다(run_id FK)")
    void agentStepRequiresRun() {
        assertForeignKeyViolation(() -> insertStep(MISSING_ID, 1));
    }

    @Test
    @DisplayName("상태값은 CHECK: 실행의 trigger_kind, status, visibility")
    void agentRunValuesAreChecked() {
        long roomId = newRoom();

        for (String trigger : new String[] {"HOURLY", "REPLY", "MINUTES_READY", "VOTE_CLOSED",
                "ASSIGNMENT_REJECTED", "COMPLAINT_BATCH", "PRE_SUBMISSION"}) {
            assertThatCode(() -> insertRun(roomId, trigger, newKey())).doesNotThrowAnyException();
        }
        long runId = insertRun(roomId, "REPLY", newKey());
        for (String status : new String[] {
                "QUEUED", "RUNNING", "INTERRUPTED", "SUCCEEDED", "FAILED", "LIMITED"}) {
            assertThatCode(() -> jdbc.update("update agent_runs set status = ? where id = ?", status, runId))
                    .doesNotThrowAnyException();
        }
        assertCheckViolation(() -> insertRun(roomId, "DAILY", newKey()));
        assertCheckViolation(() -> jdbc.update("update agent_runs set status = 'DONE' where id = ?", runId));
        assertCheckViolation(() -> jdbc.update("update agent_runs set visibility = 'PUBLIC' where id = ?", runId));
    }

    // ---------------------------------------------------------------- 엔티티

    @Test
    @DisplayName("새 실행은 QUEUED이고, 시작하면 RUNNING, 한도를 넘으면 LIMITED와 종료 시각이 남는다")
    void agentRunTransitions() {
        AgentRun run = runs.saveAndFlush(AgentRun.queue(
                newRoom(), TriggerType.REPLY, newKey(), RunVisibility.TEAM, null));
        long id = run.getId();
        assertThat(row("agent_runs", id))
                .containsEntry("status", "QUEUED")
                .containsEntry("trigger_kind", "REPLY")
                .containsEntry("visibility", "TEAM")
                .containsEntry("private_member_id", null)
                .containsEntry("ended_at", null);

        run.markRunning();
        run = runs.saveAndFlush(run);
        assertThat(row("agent_runs", id)).containsEntry("status", "RUNNING").containsEntry("ended_at", null);

        run.markLimited(NOW.plusSeconds(60));
        runs.saveAndFlush(run);
        assertThat(row("agent_runs", id)).containsEntry("status", "LIMITED");
        assertThat(instant("agent_runs", "ended_at", id)).isEqualTo(NOW.plusSeconds(60));
    }

    // ERD: 방 공개 실행과 PRIVATE 실행의 체크포인트를 나눈다. 형식은 정해진 것이 없어 다르기만 하면 된다
    @Test
    @DisplayName("방 공개 실행과 비공개 실행은 서로 다른 checkpoint thread를 쓴다")
    void privateRunUsesSeparateCheckpointThread() {
        long roomId = newRoom();
        long teamRun = runs.saveAndFlush(AgentRun.queue(
                roomId, TriggerType.HOURLY, newKey(), RunVisibility.TEAM, null)).getId();
        long privateRun = runs.saveAndFlush(AgentRun.queue(
                roomId, TriggerType.COMPLAINT_BATCH, newKey(), RunVisibility.PRIVATE, MEMBER_ID)).getId();

        assertThat(row("agent_runs", privateRun))
                .containsEntry("visibility", "PRIVATE")
                .containsEntry("private_member_id", MEMBER_ID);
        assertThat((String) row("agent_runs", teamRun).get("checkpoint_thread_id")).isNotBlank();
        assertThat((String) row("agent_runs", privateRun).get("checkpoint_thread_id"))
                .isNotBlank()
                .isNotEqualTo(row("agent_runs", teamRun).get("checkpoint_thread_id"));
    }

    @Test
    @DisplayName("도구 호출은 IN_PROGRESS로 예약하고, 끝나면 결과 코드로 바꾼다")
    void agentStepReserveAndComplete() {
        long runId = insertRun(newRoom(), "REPLY", newKey());

        AgentStep step = steps.saveAndFlush(
                AgentStep.reserve(runId, 1, "send_message", "진행 상황을 묻습니다", true));
        long id = step.getId();
        assertThat(row("agent_steps", id))
                .containsEntry("run_id", runId)
                .containsEntry("sequence", 1)
                .containsEntry("tool_name", "send_message")
                .containsEntry("reason_summary", "진행 상황을 묻습니다")
                .containsEntry("is_write", true)
                .containsEntry("result_code", "IN_PROGRESS");

        step.complete("FOLLOWUP_LIMIT");
        steps.saveAndFlush(step);
        assertThat(row("agent_steps", id)).containsEntry("result_code", "FOLLOWUP_LIMIT");
    }

    @Test
    @DisplayName("팀 메시지는 TEAM이고 개인 소유자가 없으며 넘긴 값이 그대로 저장된다")
    void teamMessageFactory() {
        long roomId = newRoom();
        long runId = insertRun(roomId, "HOURLY", newKey());
        long originalId = insertMessage(roomId, 1);

        long id = messages.saveAndFlush(Message.team(roomId, 2L, SenderKind.AGENT, null, MessageKind.FOLLOWUP,
                "어디까지 진행했나요?", originalId, runId, null)).getId();

        assertThat(row("messages", id))
                .containsEntry("room_id", roomId)
                .containsEntry("sequence", 2L)
                .containsEntry("visibility", "TEAM")
                .containsEntry("private_member_id", null)
                .containsEntry("sender_kind", "AGENT")
                .containsEntry("sender_member_id", null)
                .containsEntry("kind", "FOLLOWUP")
                .containsEntry("body", "어디까지 진행했나요?")
                .containsEntry("reply_to_id", originalId)
                .containsEntry("agent_run_id", runId)
                .containsEntry("vote_id", null);
    }

    @Test
    @DisplayName("팔로업은 질문으로 만들고 답장 분류를 기록한다")
    void followupAskAndClassify() {
        long roomId = newRoom();
        long taskId = insertTask(roomId);
        long questionId = insertMessage(roomId, 1);

        Followup followup = followups.saveAndFlush(
                Followup.ask(roomId, MEMBER_ID, LocalDate.parse("2026-12-14"), taskId, questionId));
        long id = followup.getId();
        assertThat(row("followups", id))
                .containsEntry("room_id", roomId)
                .containsEntry("member_id", MEMBER_ID)
                .containsEntry("task_id", taskId)
                .containsEntry("question_message_id", questionId)
                .containsEntry("reply_message_id", null)
                .containsEntry("reply_class", null)
                .containsEntry("responded_at", null);
        assertThat(jdbc.queryForObject("select local_date from followups where id = ?", LocalDate.class, id))
                .isEqualTo(LocalDate.parse("2026-12-14"));

        followup.classify(ReplyClass.BLOCKED);
        followups.saveAndFlush(followup);
        assertThat(row("followups", id)).containsEntry("reply_class", "BLOCKED");
    }

    // 두 번째 답장을 조용히 무시할지 예외를 던질지는 정해진 것이 없어, 첫 기록이 남는지만 확인한다
    @Test
    @DisplayName("답장은 첫 번째 것만 기록된다")
    void followupKeepsFirstReply() {
        long roomId = newRoom();
        long questionId = insertMessage(roomId, 1);
        long firstReply = insertMessage(roomId, 2);
        long secondReply = insertMessage(roomId, 3);
        Followup followup = followups.saveAndFlush(Followup.ask(
                roomId, MEMBER_ID, LocalDate.parse("2026-12-14"), insertTask(roomId), questionId));
        long id = followup.getId();

        followup.recordReply(firstReply, NOW);
        followup = followups.saveAndFlush(followup);
        Followup saved = followup;
        catchThrowable(() -> saved.recordReply(secondReply, NOW.plusSeconds(60)));
        followups.saveAndFlush(saved);

        assertThat(row("followups", id)).containsEntry("reply_message_id", firstReply);
        assertThat(instant("followups", "responded_at", id)).isEqualTo(NOW);
    }

    // ---------------------------------------------------------------- 도우미

    /** 저장된 행을 컬럼 이름으로 읽는다. 테이블 이름은 테스트 코드의 상수만 넘긴다. */
    private Map<String, Object> row(String table, long id) {
        return jdbc.queryForMap("select * from " + table + " where id = ?", id);
    }

    private Instant instant(String table, String column, long id) {
        return jdbc.queryForObject(
                "select " + column + " from " + table + " where id = ?", OffsetDateTime.class, id).toInstant();
    }

    private static long newRoom() {
        return ROOM_IDS.incrementAndGet();
    }

    private static String newKey() {
        return UUID.randomUUID().toString();
    }

    private static void assertCheckViolation(Runnable write) {
        assertThatThrownBy(write::run)
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("check constraint");
    }

    private static void assertForeignKeyViolation(Runnable write) {
        assertThatThrownBy(write::run)
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("foreign key constraint");
    }

    private void updateReplyClass(long followupId, String replyClass) {
        jdbc.update("update followups set reply_class = ? where id = ?", replyClass, followupId);
    }

    /** 팔로업이 가리킬 업무(이미 있는 tasks 테이블). */
    private long insertTask(long roomId) {
        return jdbc.queryForObject("""
                insert into tasks (room_id, title, required_skills, estimated_minutes, due_at, status,
                                   source, is_active, version, created_at, updated_at)
                values (?, '자료 조사', '[]'::jsonb, 60, '2026-12-20T00:00:00Z', 'TODO',
                        'MANUAL', true, 0, '2026-12-14T00:00:00Z', '2026-12-14T00:00:00Z')
                returning id
                """, Long.class, roomId);
    }

    /** 제약과 무관한 테스트에서 쓰는 평범한 팀 메시지. */
    private long insertMessage(long roomId, long sequence) {
        return insertMessage(roomId, sequence, "TEAM", null, "AGENT", "FOLLOWUP");
    }

    private long insertMessage(long roomId, long sequence, String visibility, Long privateMemberId,
            String senderKind, String kind) {
        return jdbc.queryForObject("""
                insert into messages (room_id, sequence, visibility, private_member_id, sender_kind, kind,
                                      body, created_at, updated_at)
                values (?, ?, ?, ?, ?, ?, '진행 상황을 알려 주세요',
                        '2026-12-14T00:00:00Z', '2026-12-14T00:00:00Z')
                returning id
                """, Long.class, roomId, sequence, visibility, privateMemberId, senderKind, kind);
    }

    private long insertFollowup(long roomId, long memberId, String localDate, long taskId, long questionId) {
        return jdbc.queryForObject("""
                insert into followups (room_id, member_id, local_date, task_id, question_message_id,
                                       created_at, updated_at)
                values (?, ?, ?::date, ?, ?, '2026-12-14T00:00:00Z', '2026-12-14T00:00:00Z')
                returning id
                """, Long.class, roomId, memberId, localDate, taskId, questionId);
    }

    private long insertRun(long roomId, String triggerKind, String triggerKey) {
        return jdbc.queryForObject("""
                insert into agent_runs (room_id, trigger_kind, trigger_key, status, visibility,
                                        checkpoint_thread_id, created_at, updated_at)
                values (?, ?, ?, 'QUEUED', 'TEAM', ?, '2026-12-14T00:00:00Z', '2026-12-14T00:00:00Z')
                returning id
                """, Long.class, roomId, triggerKind, triggerKey, "room-" + roomId);
    }

    private void insertStep(long runId, int sequence) {
        jdbc.update("""
                insert into agent_steps (run_id, sequence, tool_name, reason_summary, result_code, is_write,
                                         created_at, updated_at)
                values (?, ?, 'send_message', '진행 상황을 묻습니다', 'IN_PROGRESS', true,
                        '2026-12-14T00:00:00Z', '2026-12-14T00:00:00Z')
                """, runId, sequence);
    }
}
