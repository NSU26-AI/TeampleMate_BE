/* 회의 안건용 막힌 업무 조회가 최신 분류·업무 상태·메시지 공개 범위를 지키는지 확인한다. */
package com.teamplemate.conversation;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.conversation.entity.Followup;
import com.teamplemate.conversation.entity.ReplyClass;
import com.teamplemate.conversation.entity.SenderKind;
import com.teamplemate.conversation.repository.FollowupRepository;
import com.teamplemate.conversation.service.FollowupService;
import com.teamplemate.conversation.service.MessageService;
import com.teamplemate.conversation.service.NewPrivateMessage;
import com.teamplemate.conversation.service.NewTeamMessage;
import com.teamplemate.conversation.entity.MessageKind;
import com.teamplemate.vote.VoteRows;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class BlockedFollowupQueryIntegrationTest {

    @Autowired
    private JdbcTemplate jdbc;
    @Autowired
    private FollowupService followups;
    @Autowired
    private MessageService messages;
    @Autowired
    private FollowupRepository followupRepository;

    private long roomId;
    private long ownerId;
    private long memberId;

    @BeforeEach
    void seed() {
        VoteRows.clear(jdbc);
        roomId = VoteRows.room(jdbc);
        ownerId = VoteRows.owner(jdbc, roomId);
        memberId = VoteRows.member(jdbc, roomId, "팀원", "ACTIVE");
    }

    @Test
    void returnsOnlyLatestBlockedRepliesForActiveIncompleteTasksInTheSameRoom() {
        long blockedTask = VoteRows.task(jdbc, roomId, "발표 자료 정리");
        long staleTask = VoteRows.task(jdbc, roomId, "회의 장소 예약");
        long doneTask = VoteRows.task(jdbc, roomId, "완료 업무");
        long cancelledTask = VoteRows.task(jdbc, roomId, "취소 업무");
        long inactiveTask = VoteRows.task(jdbc, roomId, "비활성 업무");
        long privateTask = VoteRows.task(jdbc, roomId, "개인 답장 업무");
        long otherRoom = VoteRows.room(jdbc);
        long foreignTask = VoteRows.task(jdbc, otherRoom, "다른 방 업무");

        jdbc.update("update tasks set status = 'DONE' where id = ?", doneTask);
        jdbc.update("update tasks set status = 'CANCELLED' where id = ?", cancelledTask);
        jdbc.update("update tasks set is_active = false where id = ?", inactiveTask);

        addReply(roomId, blockedTask, LocalDate.parse("2026-12-10"), ReplyClass.BLOCKED, false,
                "외부 자료를 기다리고 있습니다", Instant.parse("2026-12-10T09:00:00Z"));
        addReply(roomId, staleTask, LocalDate.parse("2026-12-11"), ReplyClass.BLOCKED, false,
                "이전에는 막혔습니다", Instant.parse("2026-12-11T09:00:00Z"));
        addReply(roomId, staleTask, LocalDate.parse("2026-12-12"), ReplyClass.PROGRESS, false,
                "이제 진행 중입니다", Instant.parse("2026-12-12T09:00:00Z"));
        addReply(roomId, doneTask, LocalDate.parse("2026-12-13"), ReplyClass.BLOCKED, false,
                "완료됐습니다", Instant.parse("2026-12-13T09:00:00Z"));
        addReply(roomId, cancelledTask, LocalDate.parse("2026-12-14"), ReplyClass.BLOCKED, false,
                "취소됐습니다", Instant.parse("2026-12-14T09:00:00Z"));
        addReply(roomId, inactiveTask, LocalDate.parse("2026-12-15"), ReplyClass.BLOCKED, false,
                "초안 업무입니다", Instant.parse("2026-12-15T09:00:00Z"));
        addReply(roomId, privateTask, LocalDate.parse("2026-12-16"), ReplyClass.BLOCKED, true,
                "개인 답장은 노출하지 않습니다", Instant.parse("2026-12-16T09:00:00Z"));
        addReply(otherRoom, foreignTask, LocalDate.parse("2026-12-17"), ReplyClass.BLOCKED, false,
                "다른 방 답장", Instant.parse("2026-12-17T09:00:00Z"));

        List<FollowupService.BlockedTask> result = followups.currentBlockedTasks(roomId);

        assertThat(result).containsExactly(new FollowupService.BlockedTask(blockedTask, "발표 자료 정리",
                "외부 자료를 기다리고 있습니다"));
    }

    private void addReply(long targetRoomId, long taskId, LocalDate day, ReplyClass replyClass, boolean privateReply,
            String text, Instant at) {
        var question = messages.postTeam(new NewTeamMessage(targetRoomId, SenderKind.AGENT, null,
                MessageKind.FOLLOWUP, "진행 상황을 알려 주세요", null, null, null));
        var reply = privateReply
                ? messages.postPrivate(new NewPrivateMessage(targetRoomId, memberId, SenderKind.MEMBER,
                        MessageKind.CHAT, text, null, null, null))
                : messages.postTeam(new NewTeamMessage(targetRoomId, SenderKind.MEMBER, memberId,
                        MessageKind.CHAT, text, question.getId(), null, null));
        Followup followup = Followup.ask(targetRoomId, memberId, day, taskId, question.getId());
        followup.recordReply(reply.getId(), at);
        followup.classify(replyClass);
        followupRepository.saveAndFlush(followup);
    }
}
