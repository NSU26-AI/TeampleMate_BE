/*
 * 팀 메시지와 1:1 메시지를 저장하는 유스케이스. 팀 메시지는 방별, 1:1 메시지는 (방, 주인)별로 순번을 매기고, 커밋 후 알림이 나가도록 이벤트를 낸다.
 *
 * 누가 부르나: 도구 send_message(MessageToolController, FollowupService)와 팀 메시지를 만드는 다른 유스케이스.
 *            1:1 메시지(postPrivate, privateBody)는 고충 처리(complaint)가 쓴다.
 * 무엇을 부르나: MessageRepository. 알림은 MessagePushListener가 맡는다.
 */
package com.teamplemate.conversation.service;

import com.teamplemate.conversation.entity.Message;
import com.teamplemate.conversation.entity.SenderKind;
import com.teamplemate.conversation.entity.Visibility;
import com.teamplemate.conversation.repository.MessageRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MessageService {

    private final MessageRepository messages;
    private final ApplicationEventPublisher events;

    public MessageService(MessageRepository messages, ApplicationEventPublisher events) {
        this.messages = messages;
        this.events = events;
    }

    /**
     * 팀 메시지를 저장하고 방 전체에 알린다. 부르는 쪽에 트랜잭션이 있으면 함께 커밋한다.
     *
     * @throws ApiException replyToId가 이 방의 팀 메시지가 아니면 RESOURCE_NOT_FOUND
     */
    @Transactional
    public Message postTeam(NewTeamMessage message) {
        return post(message, null);
    }

    /** 팀 대화에 저장하되 알림은 한 사람에게만 보낸다(팔로업 질문). 예외는 postTeam과 같다. */
    @Transactional
    public Message postTeamNotifying(NewTeamMessage message, long memberId) {
        return post(message, memberId);
    }

    /**
     * 1:1 메시지를 저장한다. 알림은 팀원이 아닌 발신자(에이전트·시스템)일 때 주인에게만 보낸다.
     * 본인이 쓴 메시지는 알릴 상대가 없다. 부르는 쪽에 트랜잭션이 있으면 함께 커밋한다.
     *
     * @throws ApiException replyToId가 이 방의 같은 주인의 1:1 메시지가 아니면 RESOURCE_NOT_FOUND
     */
    @Transactional
    public Message postPrivate(NewPrivateMessage m) {
        // 순번은 이 주인의 1:1 안에서만 센다. 팀 순번을 건드리면 빈 번호로 접수 시각이 드러난다.
        // 방 잠금은 팀 메시지와 같은 것을 써서 동시 요청을 한 줄로 세운다
        messages.lockRoom(m.roomId());
        if (m.replyToId() != null) {
            requirePrivateMessage(m.roomId(), m.ownerMemberId(), m.replyToId());
        }
        long sequence = messages.maxPrivateSequence(m.roomId(), m.ownerMemberId()) + 1;
        Message saved = messages.save(Message.privateOf(m.roomId(), sequence,
                m.ownerMemberId(), m.sender(), m.kind(), m.body(), m.replyToId(), m.agentRunId(), m.approvalId()));
        if (m.sender() != SenderKind.MEMBER) {
            events.publishEvent(new MessagePosted(m.roomId(), m.ownerMemberId()));
        }
        return saved;
    }

    /**
     * 1:1 메시지의 본문을 읽는다. complaint가 고충 원문을 분류에 넘길 때 쓴다.
     *
     * @throws ApiException 이 방의 같은 주인의 1:1 메시지가 아니면 RESOURCE_NOT_FOUND
     */
    @Transactional(readOnly = true)
    public String privateBody(long roomId, long ownerMemberId, long messageId) {
        return requirePrivateMessage(roomId, ownerMemberId, messageId).getBody();
    }

    private Message post(NewTeamMessage m, Long notifyMemberId) {
        // 순번은 "지금의 최댓값 + 1"이라, 방 잠금 없이는 동시에 온 두 요청이 같은 번호를 읽는다
        messages.lockRoom(m.roomId());
        if (m.replyToId() != null) {
            requireTeamMessage(m.roomId(), m.replyToId());
        }
        Message saved = messages.save(Message.team(m.roomId(), messages.maxTeamSequence(m.roomId()) + 1, m.sender(),
                m.senderMemberId(), m.kind(), m.body(), m.replyToId(), m.agentRunId(), m.voteId()));
        events.publishEvent(new MessagePosted(m.roomId(), notifyMemberId));
        return saved;
    }

    // 다른 방이나 1:1 메시지는 존재 여부까지 숨겨 404로 답한다(CLAUDE.md 6절)
    private void requireTeamMessage(long roomId, long messageId) {
        messages.findById(messageId)
                .filter(found -> found.getRoomId() == roomId && found.getVisibility() == Visibility.TEAM)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
    }

    // 타인의 1:1 메시지도 같은 404다
    private Message requirePrivateMessage(long roomId, long ownerMemberId, long messageId) {
        return messages.findById(messageId)
                .filter(found -> found.getRoomId() == roomId && found.getVisibility() == Visibility.PRIVATE
                        && found.getPrivateMemberId() == ownerMemberId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
    }
}
