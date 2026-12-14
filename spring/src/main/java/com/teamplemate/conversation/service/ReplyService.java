/*
 * 팀 답장(A071, F-11). 팀원의 말을 팀 대화에 남기고, 팔로업 질문의 첫 답장이면 기록한 뒤
 * 답장을 분류할 에이전트 실행(REPLY)을 대기시킨다. 여기서 AI를 부르지는 않는다.
 * 일반 대화는 실행을 만들지 않는다(API 명세 A071).
 *
 * 누가 부르나: MessageController. 방 구성원 확인은 호출자가 먼저 한다.
 * 무엇을 부르나: FollowupRepository, MessageService, agentrun의 AgentRunService, 방 시계.
 */
package com.teamplemate.conversation.service;

import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.agentrun.service.TriggerType;
import com.teamplemate.conversation.entity.Followup;
import com.teamplemate.conversation.entity.Message;
import com.teamplemate.conversation.entity.MessageKind;
import com.teamplemate.conversation.entity.SenderKind;
import com.teamplemate.conversation.repository.FollowupRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.RoomClockPort;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ReplyService {

    private final FollowupRepository followups;
    private final MessageService messages;
    private final AgentRunService runs;
    private final RoomClockPort clock;

    public ReplyService(FollowupRepository followups, MessageService messages, AgentRunService runs,
            RoomClockPort clock) {
        this.followups = followups;
        this.messages = messages;
        this.runs = runs;
        this.clock = clock;
    }

    /**
     * 팀 대화에 말을 남긴다. 알림은 방 전체에 간다.
     *
     * @param memberId  말한 팀원
     * @param replyToId 답장이 아니면 null
     * @return 저장한 메시지
     * @throws ApiException 답장 대상이 이 방의 팀 메시지가 아니면 RESOURCE_NOT_FOUND,
     *                      남에게 온 팔로업 질문에 답하면 FORBIDDEN
     */
    @Transactional
    public Message reply(long roomId, long memberId, String text, Long replyToId) {
        // 팔로업 행을 가장 먼저 잠근다. 동시에 온 답장이 함께 "첫 답장"이 되는 것을 막는다.
        // A100(ReplyClassService)도 "팔로업 행 → 방 잠금" 순서라 서로 엇갈려 멈추지 않는다
        Optional<Followup> question = replyToId == null
                ? Optional.empty()
                : followups.findForUpdateByRoomIdAndQuestionMessageId(roomId, replyToId);
        // 질문에는 대상 본인만 답할 수 있다
        if (question.isPresent() && question.get().getMemberId() != memberId) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }

        Message saved = messages.postTeam(new NewTeamMessage(roomId, SenderKind.MEMBER, memberId,
                MessageKind.CHAT, text, replyToId, null, null));

        // 두 번째부터의 답장은 평범한 대화다
        question.filter(followup -> followup.getReplyMessageId() == null).ifPresent(followup -> {
            followup.recordReply(saved.getId(), clock.roomNow(roomId));
            runs.start(roomId, TriggerType.REPLY, String.valueOf(saved.getId()));
        });
        return saved;
    }
}
