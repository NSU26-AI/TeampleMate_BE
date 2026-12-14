/*
 * 내 고충 조회(A074, A075). 항상 방과 제보자 본인으로 거른다. 방장에게도 예외가 없다(API 명세: REPORTER).
 *
 * 누가 부르나: ComplaintController. 방 구성원 확인은 호출자가 먼저 한다.
 * 무엇을 부르나: ComplaintRepository, ProposalApprovalRepository, RuleProposalRepository(모두 complaint 소유),
 *              RulePublishPolicy, 방 시계(RoomClockPort).
 */
package com.teamplemate.complaint.service;

import com.teamplemate.complaint.dto.ComplaintResponse;
import com.teamplemate.complaint.entity.ApprovalStatus;
import com.teamplemate.complaint.entity.Complaint;
import com.teamplemate.complaint.entity.RuleProposal;
import com.teamplemate.complaint.repository.ComplaintRepository;
import com.teamplemate.complaint.repository.ProposalApprovalRepository;
import com.teamplemate.complaint.repository.RuleProposalRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.RoomClockPort;
import java.time.ZoneOffset;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ComplaintQueryService {

    private final ComplaintRepository complaints;
    private final RuleProposalRepository proposals;
    private final ProposalApprovalRepository approvals;

    private final RulePublishPolicy publishPolicy;
    private final RoomClockPort clock;

    public ComplaintQueryService(ComplaintRepository complaints, RuleProposalRepository proposals,
            ProposalApprovalRepository approvals, RulePublishPolicy publishPolicy, RoomClockPort clock) {
        this.publishPolicy = publishPolicy;
        this.clock = clock;
        this.complaints = complaints;
        this.proposals = proposals;
        this.approvals = approvals;
    }

    /** 이 방에서 내가 접수한 고충을 최신순으로 돌려준다. 없으면 빈 목록이다. */
    @Transactional(readOnly = true)
    public List<ComplaintResponse> mine(long roomId, long memberId) {
        return complaints.findByRoomIdAndReporterMemberIdOrderByCreatedAtDescIdDesc(roomId, memberId).stream()
                .map(this::response)
                .toList();
    }

    /**
     * 내 고충 한 건.
     *
     * @throws ApiException 없거나, 다른 방이거나, 타인의 고충이면 모두 RESOURCE_NOT_FOUND(존재 여부를 숨긴다)
     */
    @Transactional(readOnly = true)
    public ComplaintResponse get(long roomId, long memberId, long complaintId) {
        return complaints.findById(complaintId)
                .filter(found -> found.getRoomId() == roomId && found.getReporterMemberId() == memberId)
                .map(this::response)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
    }

    private ComplaintResponse response(Complaint complaint) {
        Long proposalId = complaint.getRuleProposalId();
        String approvalId = null;
        String resultVoteId = null;
        if (proposalId != null) {
            // 본인이 답해야 하는 확인 카드만 알려 준다. 기한이 지났으면 저장 상태가 PENDING이어도 뺀다
            approvalId = approvals.findFirstByProposalIdAndStatusOrderByIdDesc(proposalId, ApprovalStatus.PENDING)
                    .filter(approval -> !publishPolicy.isPast(approval.getExpiresAt(),
                            clock.roomNow(complaint.getRoomId())))
                    .map(approval -> String.valueOf(approval.getId()))
                    .orElse(null);
            // 게시 전에는 투표 ID가 없다
            resultVoteId = proposals.findById(proposalId)
                    .map(RuleProposal::getPublishedVoteId)
                    .map(String::valueOf)
                    .orElse(null);
        }
        return new ComplaintResponse(String.valueOf(complaint.getId()),
                complaint.getCategory() == null ? "UNCLASSIFIED" : complaint.getCategory().name(),
                complaint.getStatus().name(), complaint.getSummary(), approvalId, resultVoteId,
                complaint.getNextCheckAt() == null ? null : complaint.getNextCheckAt().atOffset(ZoneOffset.UTC));
    }
}
