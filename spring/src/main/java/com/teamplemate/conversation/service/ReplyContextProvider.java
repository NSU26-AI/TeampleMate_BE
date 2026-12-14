/*
 * REPLY 실행의 문맥 제공자: 팀원이 팔로업에 답한 글을 AI에 넘길 문맥으로 만든다(이슈 #34 작업 7).
 *
 * 키 = 답장 메시지 ID. 값 = {replyMessageId, replyText, memberId, taskId(팔로업 연결이 있을 때만)}.
 * taskId는 followups.reply_message_id가 이 메시지를 가리키는 행의 task_id다.
 * 누가 부르나: AgentRunService.claim. 무엇을 부르나: conversation의 MessageRepository, FollowupRepository.
 *
 * 1:1(PRIVATE) 메시지는 고충 원문일 수 있으므로 팀 메시지(TEAM)가 아니면 빈 맵이다(CLAUDE.md 7절).
 */
package com.teamplemate.conversation.service;

import com.teamplemate.agentrun.service.TriggerContextProvider;
import com.teamplemate.agentrun.service.TriggerType;
import com.teamplemate.conversation.entity.Message;
import com.teamplemate.conversation.entity.Visibility;
import com.teamplemate.conversation.repository.FollowupRepository;
import com.teamplemate.conversation.repository.MessageRepository;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class ReplyContextProvider implements TriggerContextProvider {

    private final MessageRepository messages;
    private final FollowupRepository followups;

    public ReplyContextProvider(MessageRepository messages, FollowupRepository followups) {
        this.messages = messages;
        this.followups = followups;
    }

    @Override
    public boolean supports(TriggerType trigger) {
        return trigger == TriggerType.REPLY;
    }

    @Override
    @Transactional(readOnly = true)
    public Map<String, String> contextFor(long roomId, String triggerKey) {
        long messageId;
        try {
            messageId = Long.parseLong(triggerKey);
        } catch (NumberFormatException e) {
            return Map.of();
        }
        // 다른 방의 메시지, 1:1 메시지, 시스템 메시지(보낸 사람 없음)는 문맥을 만들지 않는다
        Optional<Message> found = messages.findById(messageId)
                .filter(message -> message.getRoomId() == roomId)
                .filter(message -> message.getVisibility() == Visibility.TEAM)
                .filter(message -> message.getSenderMemberId() != null);
        if (found.isEmpty()) {
            return Map.of();
        }
        Message reply = found.get();
        Map<String, String> context = new LinkedHashMap<>();
        context.put("replyMessageId", String.valueOf(reply.getId()));
        context.put("replyText", reply.getBody());
        context.put("memberId", String.valueOf(reply.getSenderMemberId()));
        // 팔로업과 연결되지 않은 답장은 taskId만 생략한다
        followups.findByRoomIdAndReplyMessageId(roomId, messageId)
                .ifPresent(followup -> context.put("taskId", String.valueOf(followup.getTaskId())));
        return context;
    }
}
