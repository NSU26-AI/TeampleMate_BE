/*
 * 1:1 메시지 접수(A073). 원문은 본인의 PRIVATE 메시지로만 저장하고, 새 말이면 고충을 RECEIVED로 만든다.
 *
 * 누가 부르나: PrivateMessageController. 방 구성원 확인은 호출자가 먼저 한다.
 * 무엇을 부르나: conversation의 MessageService(메시지 저장·본인 알림), ComplaintRepository.
 *
 * 접수 즉시에는 투표, 규칙 제안, 에이전트 실행을 만들지 않는다. 분류와 데이터 확인은 배치 시각의 일이다(API 명세 A073).
 * 원문은 이 서비스에서 로그에 남기거나 고충 행에 복사하지 않는다(CLAUDE.md 7절).
 */
package com.teamplemate.complaint.service;

import com.teamplemate.complaint.entity.Complaint;
import com.teamplemate.complaint.repository.ComplaintRepository;
import com.teamplemate.conversation.dto.MessageResponse;
import com.teamplemate.conversation.entity.MessageKind;
import com.teamplemate.conversation.entity.SenderKind;
import com.teamplemate.conversation.service.MessageService;
import com.teamplemate.conversation.service.NewPrivateMessage;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ComplaintIntakeService {

    private static final String ACKNOWLEDGEMENT = "접수했어요. 정해진 시간에 기록을 확인한 뒤 알려 드릴게요.";

    private final MessageService messages;
    private final ComplaintRepository complaints;

    public ComplaintIntakeService(MessageService messages, ComplaintRepository complaints) {
        this.messages = messages;
        this.complaints = complaints;
    }

    /**
     * 본인의 1:1 메시지를 저장한다. 답장이 아니면 고충 1건을 만들고 접수 확인을 본인에게 보낸다.
     * 셋은 한 트랜잭션이라 하나라도 실패하면 모두 남지 않고 알림도 나가지 않는다.
     *
     * @param replyToId 답장이 아니면 null. 답장은 대화를 이어 가는 말이라 고충을 새로 만들지 않는다
     * @return 저장한 본인 메시지(접수 확인이 아니다)
     * @throws com.teamplemate.shared.error.ApiException replyToId가 이 방의 본인 1:1 메시지가 아니면
     *                                                   RESOURCE_NOT_FOUND
     */
    @Transactional
    public MessageResponse receive(long roomId, long memberId, String text, Long replyToId) {
        var saved = messages.postPrivate(new NewPrivateMessage(roomId, memberId, SenderKind.MEMBER,
                MessageKind.CHAT, text, replyToId, null, null));
        if (replyToId == null) {
            complaints.save(Complaint.receive(roomId, memberId, saved.getId()));
            messages.postPrivate(new NewPrivateMessage(roomId, memberId, SenderKind.SYSTEM,
                    MessageKind.PRIVATE_REPLY, ACKNOWLEDGEMENT, null, null, null));
        }
        // 팀원이 쓴 말에는 에이전트의 판단 기록이 없다
        return MessageResponse.of(saved, false);
    }
}
