/*
 * 규칙 투표 결과를 적용한다(F-13). 고충에서 나온 규칙이면 고충을 끝내고 제보자에게만 1:1로 알린다.
 *
 * 누가 부르나: vote 도메인의 VoteApplier. 적용과 투표의 APPLIED 전이가 한 트랜잭션이다.
 * 무엇을 부르나: complaint 저장소, MessageService(1:1 알림).
 *
 * 팀에는 아무것도 남기지 않는다. 투표 결과는 투표 화면에 이미 보이고, 팀 메시지를 더 쓰면
 * 고충에서 나온 규칙과 데이터 패턴 규칙이 구별될 수 있다.
 */
package com.teamplemate.complaint.service;

import com.teamplemate.complaint.entity.Complaint;
import com.teamplemate.complaint.repository.ComplaintRepository;
import com.teamplemate.complaint.repository.RuleProposalRepository;
import com.teamplemate.conversation.entity.MessageKind;
import com.teamplemate.conversation.entity.SenderKind;
import com.teamplemate.conversation.service.MessageService;
import com.teamplemate.conversation.service.NewPrivateMessage;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.vote.entity.VoteKind;
import com.teamplemate.vote.service.VoteOutcome;
import com.teamplemate.vote.service.VoteResultHandler;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class RuleResultHandler implements VoteResultHandler {

    private final RuleProposalRepository proposals;
    private final ComplaintRepository complaints;
    private final MessageService messages;

    public RuleResultHandler(RuleProposalRepository proposals, ComplaintRepository complaints,
            MessageService messages) {
        this.proposals = proposals;
        this.complaints = complaints;
        this.messages = messages;
    }

    @Override
    public VoteKind kind() {
        return VoteKind.TEAM_RULE;
    }

    @Override
    @Transactional
    public void apply(VoteOutcome outcome) {
        Long complaintId = proposals.findLinkByIdAndRoomId(outcome.ruleProposalId(), outcome.roomId())
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND))
                .getComplaintId();
        if (complaintId == null) {
            return;
        }
        Complaint complaint = complaints.findByIdForUpdate(complaintId).orElseThrow();
        complaint.closeAfterVote();
        messages.postPrivate(new NewPrivateMessage(outcome.roomId(), complaint.getReporterMemberId(),
                SenderKind.AGENT, MessageKind.PRIVATE_REPLY,
                "투표가 끝났어요. 채택된 규칙: ‘" + outcome.label() + "’", null, null, null));
    }
}
