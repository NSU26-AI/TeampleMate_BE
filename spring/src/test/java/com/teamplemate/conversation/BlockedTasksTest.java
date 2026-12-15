/*
 * 회의 안건 초안용 "막힌 업무" 조회(FollowupService.currentBlockedTasks, 이슈 #114)의 수용 기준 통합 테스트.
 * 막으려는 잘못:
 *   - 예전 답장이 BLOCKED였다는 이유로 이미 풀린 업무를 안건에 올리는 것(최신 응답만 본다)
 *   - 끝났거나 비활성인 업무, 다른 방의 업무를 안건에 올리는 것
 *   - 1:1(PRIVATE) 답장 본문이 팀 안건으로 새는 것(고충 익명성)
 * 준비 방식: 업무는 TaskCreationService로 만들고, 팔로업과 메시지는 SQL로 직접 넣는다
 * (팔로업은 하루 1회 제한이 있어 서비스로는 같은 업무에 여러 건을 만들기 어렵다).
 */
package com.teamplemate.conversation;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.conversation.dto.BlockedTask;
import com.teamplemate.conversation.service.FollowupService;
import com.teamplemate.shared.port.FakeRoomClockPort;
import com.teamplemate.task.port.FakeAssigneeCandidatePort;
import com.teamplemate.task.service.TaskCreationService;
import com.teamplemate.task.service.TaskCreationService.NewTaskCommand;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class BlockedTasksTest {

    private static final long ROOM = 1L;
    private static final long OTHER_ROOM = 2L;
    private static final long ME = 10L;
    private static final long MATE = 11L;
    private static final Instant NOW = Instant.parse("2026-12-14T00:00:00Z");
    private static final Instant DUE = Instant.parse("2026-12-15T00:00:00Z");

    private final JdbcTemplate jdbc;
    private final TaskCreationService creation;
    private final FollowupService followupService;
    private final FakeRoomClockPort clock;
    private final FakeAssigneeCandidatePort candidates;

    // 팔로업은 (방, 사람, 날짜)가 유일해서, 시드마다 날짜를 하루씩 늘린다
    private int seedDay;

    @Autowired
    BlockedTasksTest(JdbcTemplate jdbc, TaskCreationService creation, FollowupService followupService,
            FakeRoomClockPort clock, FakeAssigneeCandidatePort candidates) {
        this.jdbc = jdbc;
        this.creation = creation;
        this.followupService = followupService;
        this.clock = clock;
        this.candidates = candidates;
    }

    @BeforeEach
    void reset() {
        jdbc.execute("truncate table followups, messages, agent_steps, agent_runs, task_rubric_links, "
                + "task_events, task_steps, task_assignments, tasks restart identity cascade");
        clock.clear();
        candidates.clear();
        seedDay = 0;
        for (long roomId : new long[] {ROOM, OTHER_ROOM}) {
            clock.setRoomNow(roomId, NOW);
            clock.setRoomZone(roomId, ZoneId.of("Asia/Seoul"));
        }
    }

    @Test
    @DisplayName("최근 답장이 BLOCKED인 활성 미완료 업무는 업무 ID, 제목, 팀 공개 답장 본문으로 조회된다")
    void returnsBlockedTask() {
        long task = task(ROOM, "발표 자료 만들기");
        seed(ROOM, task, "TEAM", "BLOCKED", "자료를 못 구했어요", NOW);

        assertThat(followupService.currentBlockedTasks(ROOM))
                .containsExactly(new BlockedTask(task, "발표 자료 만들기", "자료를 못 구했어요"));
    }

    @Test
    @DisplayName("예전에 BLOCKED였어도 가장 최근 응답이 PROGRESS나 DONE이면 제외한다")
    void onlyLatestResponseCounts() {
        long progress = task(ROOM, "진행으로 바뀐 업무");
        seed(ROOM, progress, "TEAM", "BLOCKED", "막혔어요", NOW);
        seed(ROOM, progress, "TEAM", "PROGRESS", "풀렸어요", NOW.plusSeconds(3600));
        long done = task(ROOM, "끝난 응답 업무");
        seed(ROOM, done, "TEAM", "BLOCKED", "막혔어요", NOW);
        seed(ROOM, done, "TEAM", "DONE", "다 했어요", NOW.plusSeconds(3600));
        // 반대로 예전 PROGRESS 뒤에 최근 BLOCKED이면 포함한다
        long reblocked = task(ROOM, "다시 막힌 업무");
        seed(ROOM, reblocked, "TEAM", "PROGRESS", "하는 중", NOW);
        seed(ROOM, reblocked, "TEAM", "BLOCKED", "또 막혔어요", NOW.plusSeconds(3600));

        assertThat(followupService.currentBlockedTasks(ROOM)).extracting(BlockedTask::taskId)
                .containsExactly(reblocked);
    }

    @Test
    @DisplayName("DONE, CANCELLED 상태이거나 비활성인 업무는 제외한다")
    void excludesClosedAndInactiveTasks() {
        long done = task(ROOM, "완료 업무");
        long cancelled = task(ROOM, "취소 업무");
        long inactive = task(ROOM, "비활성 업무");
        long open = task(ROOM, "열린 업무");
        for (long id : new long[] {done, cancelled, inactive, open}) {
            seed(ROOM, id, "TEAM", "BLOCKED", "막혔어요", NOW);
        }
        jdbc.update("update tasks set status = 'DONE' where id = ?", done);
        jdbc.update("update tasks set status = 'CANCELLED' where id = ?", cancelled);
        jdbc.update("update tasks set is_active = false where id = ?", inactive);

        assertThat(followupService.currentBlockedTasks(ROOM)).extracting(BlockedTask::taskId)
                .containsExactly(open);
    }

    @Test
    @DisplayName("비공개(PRIVATE) 답장은 제외한다")
    void excludesPrivateReply() {
        long task = task(ROOM, "비공개 답장 업무");
        seed(ROOM, task, "PRIVATE", "BLOCKED", "비공개로만 말해요", NOW);

        assertThat(followupService.currentBlockedTasks(ROOM)).isEmpty();
    }

    @Test
    @DisplayName("다른 방의 막힌 업무는 제외한다")
    void excludesOtherRoom() {
        long mine = task(ROOM, "우리 방 업무");
        long other = task(OTHER_ROOM, "다른 방 업무");
        seed(ROOM, mine, "TEAM", "BLOCKED", "막혔어요", NOW);
        seed(OTHER_ROOM, other, "TEAM", "BLOCKED", "막혔어요", NOW);

        assertThat(followupService.currentBlockedTasks(ROOM)).extracting(BlockedTask::taskId)
                .containsExactly(mine);
    }

    @Test
    @DisplayName("답장이 없거나 분류되지 않은 팔로업만 있는 업무는 제외한다")
    void excludesUnansweredOrUnclassified() {
        long unanswered = task(ROOM, "답 없는 업무");
        seed(ROOM, unanswered, null, null, null, null);
        long unclassified = task(ROOM, "분류 전 업무");
        seed(ROOM, unclassified, "TEAM", null, "음...", NOW);

        assertThat(followupService.currentBlockedTasks(ROOM)).isEmpty();
    }

    @Test
    @DisplayName("응답 시각이 같으면 id가 큰(나중에 만든) 팔로업이 최신이다: BLOCKED 뒤 PROGRESS면 제외")
    void sameRespondedAtLargerIdWins() {
        long task = task(ROOM, "동점 업무");
        seed(ROOM, task, "TEAM", "BLOCKED", "막혔어요", NOW);
        seed(ROOM, task, "TEAM", "PROGRESS", "풀렸어요", NOW);

        assertThat(followupService.currentBlockedTasks(ROOM)).isEmpty();
    }

    @Test
    @DisplayName("예전 BLOCKED 뒤의 최신 응답이 아직 분류되지 않았으면 예전 BLOCKED로 되돌아가지 않고 제외한다")
    void latestUnclassifiedHidesOlderBlocked() {
        long task = task(ROOM, "분류 대기 업무");
        seed(ROOM, task, "TEAM", "BLOCKED", "막혔어요", NOW);
        seed(ROOM, task, "TEAM", null, "음...", NOW.plusSeconds(3600));

        assertThat(followupService.currentBlockedTasks(ROOM)).isEmpty();
    }

    @Test
    @DisplayName("예전 TEAM BLOCKED 뒤에 최신 PRIVATE BLOCKED 답장이 있으면 제외한다(가시성은 최신 선택 뒤에 거른다)")
    void latestPrivateHidesOlderTeamBlocked() {
        long task = task(ROOM, "비공개로 바뀐 업무");
        seed(ROOM, task, "TEAM", "BLOCKED", "공개로 막혔어요", NOW);
        seed(ROOM, task, "PRIVATE", "BLOCKED", "비공개로 막혔어요", NOW.plusSeconds(3600));

        assertThat(followupService.currentBlockedTasks(ROOM)).isEmpty();
    }

    @Test
    @DisplayName("같은 업무의 팔로업은 사람 구분 없이 최신 1건만 본다: 담당이 바뀌어 새 담당자가 답하면 이전 BLOCKED는 덮인다")
    void latestAcrossMembers() {
        long task = task(ROOM, "담당 바뀐 업무");
        seed(ROOM, task, "TEAM", "BLOCKED", "이전 담당자가 막혔어요", NOW, MATE);
        seed(ROOM, task, "TEAM", "PROGRESS", "새 담당자가 진행 중", NOW.plusSeconds(3600), ME);

        assertThat(followupService.currentBlockedTasks(ROOM)).isEmpty();
    }

    private long task(long roomId, String title) {
        return creation.createManual(roomId, ME, new NewTaskCommand(title, null, DUE, null, List.of(), 90,
                List.of("초안", "검토"), List.of(), null));
    }

    // 팔로업 한 건을 넣는다. replyVisibility가 null이면 답장 없는 질문만 있는 상태다
    private void seed(long roomId, long taskId, String replyVisibility, String replyClass, String replyBody,
            Instant respondedAt) {
        seed(roomId, taskId, replyVisibility, replyClass, replyBody, respondedAt, MATE);
    }

    // 질문 대상 팀원(memberId)을 지정하는 버전
    private void seed(long roomId, long taskId, String replyVisibility, String replyClass, String replyBody,
            Instant respondedAt, long memberId) {
        long question = message(roomId, "TEAM", "FOLLOWUP", "AGENT", "어디까지 됐나요?");
        Long reply = null;
        if (replyVisibility != null) {
            reply = message(roomId, replyVisibility, "CHAT", "MEMBER", replyBody);
        }
        jdbc.update("insert into followups (room_id, member_id, local_date, task_id, question_message_id, "
                        + "reply_message_id, reply_class, responded_at, created_at, updated_at) "
                        + "values (?, ?, date '2026-12-14' + ?, ?, ?, ?, ?, ?, now(), now())",
                roomId, memberId, seedDay++, taskId, question, reply, replyClass,
                respondedAt == null ? null : Timestamp.from(respondedAt));
    }

    // PRIVATE은 소유자(private_member_id)가 필수라는 CHECK를 지키고, 순번은 가시성별로 센다
    private long message(long roomId, String visibility, String kind, String senderKind, String body) {
        boolean isPrivate = visibility.equals("PRIVATE");
        return jdbc.queryForObject("insert into messages (room_id, visibility, private_member_id, "
                        + "sender_member_id, sender_kind, kind, body, sequence, created_at, updated_at) "
                        + "values (?, ?, ?, ?, ?, ?, ?, (select coalesce(max(sequence), 0) + 1 from messages "
                        + "where room_id = ? and visibility = ? and private_member_id is not distinct from ?), "
                        + "now(), now()) returning id",
                Long.class, roomId, visibility, isPrivate ? MATE : null,
                senderKind.equals("MEMBER") ? MATE : null, senderKind, kind, body, roomId, visibility,
                isPrivate ? MATE : null);
    }
}
