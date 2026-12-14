/*
 * 분류 결과를 고충 한 건에 저장한다. 심각한 내용이면 상담 안내 1:1 답장까지 한 트랜잭션으로 남긴다.
 *
 * 누가 부르나: ComplaintClassificationService. AI 호출(트랜잭션 밖)이 끝난 뒤에 부른다.
 *            별도 빈인 이유: 같은 클래스 안에서 부르면 @Transactional이 적용되지 않는다(spring.md AOP).
 * 무엇을 부르나: ComplaintRepository, conversation의 MessageService.
 */
package com.teamplemate.complaint.service;

import com.teamplemate.complaint.entity.Complaint;
import com.teamplemate.complaint.entity.ComplaintCategory;
import com.teamplemate.complaint.entity.ComplaintStatus;
import com.teamplemate.complaint.repository.ComplaintRepository;
import com.teamplemate.conversation.entity.MessageKind;
import com.teamplemate.conversation.entity.SenderKind;
import com.teamplemate.conversation.service.MessageService;
import com.teamplemate.conversation.service.NewPrivateMessage;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ComplaintClassificationWriter {

    private static final String COUNSEL_REPLY = "이 내용은 팀에 올리지 않을게요. 담당 교수님이나 학과 상담실에 먼저 이야기해 주세요.";

    private final ComplaintRepository complaints;
    private final MessageService messages;

    public ComplaintClassificationWriter(ComplaintRepository complaints, MessageService messages) {
        this.complaints = complaints;
        this.messages = messages;
    }

    /**
     * @param summary 검사를 마친 요약
     * @param serious true면 RESOLVED로 끝내고 본인에게만 상담 안내를 보낸다
     * @return 저장했으면 true. 그사이 다른 실행이 이미 처리했으면 false
     */
    @Transactional
    public boolean apply(long complaintId, ComplaintCategory category, String summary, boolean serious) {
        // 행을 잠그고 다시 확인한다. 배치가 겹쳐도 상담 안내가 두 번 가지 않는다
        Complaint complaint = complaints.findByIdForUpdate(complaintId).orElseThrow();
        if (complaint.getStatus() != ComplaintStatus.RECEIVED || complaint.getCategory() != null) {
            return false;
        }
        complaint.classify(category, summary);
        if (serious) {
            complaint.resolve();
            messages.postPrivate(new NewPrivateMessage(complaint.getRoomId(), complaint.getReporterMemberId(),
                    SenderKind.SYSTEM, MessageKind.PRIVATE_REPLY, COUNSEL_REPLY, null, null, null));
        }
        return true;
    }
}
