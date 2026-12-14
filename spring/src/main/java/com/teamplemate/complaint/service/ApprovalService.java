/*
 * 제보자 승인 대기(A108)와 확인 카드 조회·응답(A076·A077, F-14).
 * 승인해도 여기서는 게시하지 않는다. 게시는 다음 배치의 게시 작업이 저장된 승인 기록을 보고 한다.
 *
 * 누가 부르나: RuleProposalController(A108), ApprovalController(A076·A077), ComplaintBatchService(만료 처리).
 * 무엇을 부르나: agentrun의 AgentRunService, conversation의 MessageService, complaint의 repository,
 *              RuleProposalPolicy, RulePublishPolicy, 방 시계(RoomClockPort). ApprovalResponded 이벤트를 낸다.
 *
 * 잠금 순서는 A106·A107과 같이 고충 -> 제안 -> 승인이다. 순서가 다르면 서로 기다리며 멈출 수 있다(교착).
 */
package com.teamplemate.complaint.service;

import com.teamplemate.agentrun.entity.RunVisibility;
import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.agentrun.service.RunContext;
import com.teamplemate.complaint.dto.ApprovalDecisionRequest;
import com.teamplemate.complaint.dto.ApprovalResponseDto;
import com.teamplemate.complaint.dto.ProposalKeyRequest;
import com.teamplemate.complaint.entity.ApprovalStatus;
import com.teamplemate.complaint.entity.Complaint;
import com.teamplemate.complaint.entity.ProposalApproval;
import com.teamplemate.complaint.entity.ProposalStatus;
import com.teamplemate.complaint.entity.RuleProposal;
import com.teamplemate.complaint.repository.ComplaintRepository;
import com.teamplemate.complaint.repository.ProposalApprovalRepository;
import com.teamplemate.complaint.repository.ProposalReviewRepository;
import com.teamplemate.complaint.repository.RuleProposalRepository;
import com.teamplemate.conversation.entity.MessageKind;
import com.teamplemate.conversation.entity.SenderKind;
import com.teamplemate.conversation.service.MessageService;
import com.teamplemate.conversation.service.NewPrivateMessage;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.RoomClockPort;
import java.time.Instant;
import java.util.Objects;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ApprovalService {

    private static final String CARD = "이렇게 팀에 올릴게요, 괜찮아요?";

    private final AgentRunService runs;
    private final MessageService messages;
    private final ComplaintRepository complaints;
    private final RuleProposalRepository proposals;
    private final ProposalReviewRepository reviews;
    private final ProposalApprovalRepository approvals;
    private final RuleProposalPolicy draftPolicy;
    private final RulePublishPolicy publishPolicy;
    private final RoomClockPort clock;
    private final ApplicationEventPublisher events;

    public ApprovalService(AgentRunService runs, MessageService messages, ComplaintRepository complaints,
            RuleProposalRepository proposals, ProposalReviewRepository reviews,
            ProposalApprovalRepository approvals, RuleProposalPolicy draftPolicy, RulePublishPolicy publishPolicy,
            RoomClockPort clock, ApplicationEventPublisher events) {
        this.runs = runs;
        this.messages = messages;
        this.complaints = complaints;
        this.proposals = proposals;
        this.reviews = reviews;
        this.approvals = approvals;
        this.draftPolicy = draftPolicy;
        this.publishPolicy = publishPolicy;
        this.clock = clock;
        this.events = events;
    }

    /** 만료된 카드에 답한 경우. 409지만 EXPIRED로 바꾼 것은 커밋해야 해서 따로 둔다. */
    static final class ApprovalExpiredException extends ApiException {
        ApprovalExpiredException() {
            super(ErrorCode.APPROVAL_EXPIRED, ErrorCode.APPROVAL_EXPIRED.defaultMessage());
        }
    }

    // 잠근 세 행. 조회와 응답이 함께 쓴다
    private record Locked(Complaint complaint, RuleProposal proposal, ProposalApproval approval) {
    }

    /**
     * A108. 검토를 통과한 고충 제안의 동의를 구하고, 확인 카드를 1:1로 보낸 뒤 실행을 멈춘다(INTERRUPTED).
     * 같은 버전의 요청이 이미 있으면 그 요청을 돌려주며 카드와 만료 시각은 바뀌지 않는다.
     * 이 요청으로 이미 멈춘 실행이 같은 버전·해시로 다시 부르면(응답을 못 받은 재시도) 저장된 요청만 돌려준다.
     *
     * @throws ApiException INVALID_FIELD_COMBINATION(경로와 본문의 제안 ID가 다름), INVALID_RUN_CAPABILITY,
     *                      FORBIDDEN(트리거가 아니거나 제보자의 비공개 실행이 아님), RESOURCE_NOT_FOUND,
     *                      APPROVAL_VERSION_MISMATCH, INVALID_STATE(데이터 패턴 제안, 검토를 통과하지 않음)
     */
    @Transactional
    public ApprovalResponseDto request(long pathProposalId, ProposalKeyRequest request) {
        if (pathProposalId != Long.parseLong(request.proposalId())) {
            throw new ApiException(ErrorCode.INVALID_FIELD_COMBINATION);
        }
        long roomId = Long.parseLong(request.roomId());
        long runId = Long.parseLong(request.runId());
        // 실행 행을 먼저 잠근다. 동시에 온 같은 실행의 요청은 여기서 기다린 뒤 멈춘 상태를 읽는다
        AgentRunService.LockedRun locked = runs.lockRun(roomId, runId);
        RunContext run = locked.context();
        if (locked.interrupted()) {
            return existing(pathProposalId, roomId, run, request);
        }
        if (!draftPolicy.isAllowedTrigger(run.trigger()) || run.visibility() != RunVisibility.PRIVATE) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
        // 데이터 패턴 제안은 동의를 구할 제보자가 없다
        Long complaintId = proposals.findLinkByIdAndRoomId(pathProposalId, roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND))
                .getComplaintId();
        if (complaintId == null) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        Complaint complaint = complaints.findByIdForUpdate(complaintId).orElseThrow();
        if (!Objects.equals(run.privateMemberId(), complaint.getReporterMemberId())) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
        RuleProposal proposal = proposals.findByIdForUpdate(pathProposalId).orElseThrow();
        requireSameContent(proposal.getVersion(), proposal.getContentHash(), request.version(),
                request.contentHash());

        ProposalApproval approval = approvals
                .findByProposalIdAndProposalVersion(proposal.getId(), proposal.getVersion())
                .orElse(null);
        if (approval == null) {
            approval = open(complaint, proposal, runId);
        } else {
            expireIfPast(new Locked(complaint, proposal, approval), roomId);
        }
        // 답을 기다리는 실행은 더 진행하지 않는다. 이미 답이 끝난 요청이면 실행을 그대로 둔다
        if (approval.getStatus() == ApprovalStatus.PENDING) {
            runs.interrupt(runId);
        }
        return ApprovalResponseDto.of(approval, proposal);
    }

    // 멈춘 실행의 재시도. 제보자 본인의 실행이 저장된 요청과 같은 버전·해시를 가리킬 때만 돌려주고,
    // 그 밖에는 멈춘 실행의 다른 도구 호출과 똑같이 403이다(존재 여부를 알려 주지 않는다)
    private ApprovalResponseDto existing(long proposalId, long roomId, RunContext run, ProposalKeyRequest request) {
        ApiException denied = new ApiException(ErrorCode.INVALID_RUN_CAPABILITY);
        Long complaintId = proposals.findLinkByIdAndRoomId(proposalId, roomId)
                .map(RuleProposalRepository.Link::getComplaintId)
                .orElseThrow(() -> denied);
        // 잠금 순서는 고충 -> 제안
        Complaint complaint = complaints.findByIdForUpdate(complaintId).orElseThrow();
        RuleProposal proposal = proposals.findByIdForUpdate(proposalId).orElseThrow();
        ProposalApproval approval = approvals.findByProposalIdAndProposalVersion(proposalId, request.version())
                .filter(found -> found.getContentHash().equals(request.contentHash())
                        && Objects.equals(run.privateMemberId(), found.getReporterMemberId()))
                .orElseThrow(() -> denied);
        expireIfPast(new Locked(complaint, proposal, approval), roomId);
        return ApprovalResponseDto.of(approval, proposal);
    }

    /**
     * A076. 내 확인 카드. 기한이 지난 PENDING은 여기서 EXPIRED로 저장하고 돌려준다.
     *
     * @throws ApiException 없거나, 다른 방이거나, 타인의 카드면 모두 RESOURCE_NOT_FOUND
     */
    @Transactional
    public ApprovalResponseDto get(long roomId, long memberId, long approvalId) {
        Locked locked = lockOwn(roomId, memberId, approvalId);
        expireIfPast(locked, roomId);
        return ApprovalResponseDto.of(locked.approval(), locked.proposal());
    }

    /**
     * A077. 승인이나 거절을 기록하고 ApprovalResponded를 낸다. 팀에는 아직 아무것도 올리지 않는다.
     * 같은 결정을 다시 보내면 저장된 결과를 돌려준다.
     *
     * @throws ApiException RESOURCE_NOT_FOUND(get과 같음), APPROVAL_EXPIRED, APPROVAL_VERSION_MISMATCH,
     *                      INVALID_STATE(이미 다른 결정을 저장함)
     */
    @Transactional(noRollbackFor = ApprovalExpiredException.class)
    public ApprovalResponseDto respond(long roomId, long memberId, long approvalId,
            ApprovalDecisionRequest request) {
        Locked locked = lockOwn(roomId, memberId, approvalId);
        expireIfPast(locked, roomId);
        ProposalApproval approval = locked.approval();
        if (approval.getStatus() == ApprovalStatus.EXPIRED) {
            throw new ApprovalExpiredException();
        }
        requireSameContent(approval.getProposalVersion(), approval.getContentHash(), request.proposalVersion(),
                request.contentHash());
        ApprovalStatus decision = request.decision() == ApprovalDecisionRequest.Decision.APPROVE
                ? ApprovalStatus.APPROVED
                : ApprovalStatus.REJECTED;
        if (approval.getStatus() == ApprovalStatus.PENDING) {
            approval.respond(decision, clock.roomNow(roomId));
            if (decision == ApprovalStatus.APPROVED) {
                locked.complaint().approve();
                locked.proposal().approve();
            } else {
                locked.complaint().reject();
                locked.proposal().reject();
            }
            events.publishEvent(new ApprovalResponded(roomId, locked.proposal().getId(), approvalId, decision));
        } else if (approval.getStatus() != decision) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        return ApprovalResponseDto.of(approval, locked.proposal());
    }

    /**
     * 고충 처리 배치 전용. 지금 버전의 동의 요청이 기한(24시간)을 넘긴 PENDING이면 동의·고충·제안을 모두
     * EXPIRED로 저장한다(PRD F-20). 카드를 아무도 열지 않아도 끝나게 하려는 것이다.
     * 제안이나 동의 요청이 없거나, 이미 답했거나, 기한이 남았으면 아무것도 바꾸지 않는다.
     * 멈춘 실행은 여기서 닫지 않는다. 고충 행을 잠근 채 실행 행을 잠그면 A108(실행 -> 고충)과 교착한다.
     */
    @Transactional
    public void expireIfOverdue(long proposalId) {
        // 제안 행을 먼저 읽어 두면 잠근 뒤에도 옛 값이 보이므로, 연결 값만 읽는다
        RuleProposalRepository.Link link = proposals.findLinkById(proposalId).orElse(null);
        if (link == null || link.getComplaintId() == null) {
            return;
        }
        // 잠금 순서는 고충 -> 제안 -> 승인
        Complaint complaint = complaints.findByIdForUpdate(link.getComplaintId()).orElseThrow();
        RuleProposal proposal = proposals.findByIdForUpdate(proposalId).orElseThrow();
        approvals.findByProposalIdAndProposalVersion(proposalId, proposal.getVersion())
                .ifPresent(approval -> expireIfPast(new Locked(complaint, proposal, approval), link.getRoomId()));
    }

    // 새 동의 요청을 만들고 확인 카드를 보낸다
    private ProposalApproval open(Complaint complaint, RuleProposal proposal, long runId) {
        // 저장된 검토 기록이 지금 내용의 통과여야 한다(ERD "익명 고충": 호출자의 주장은 믿지 않는다)
        boolean reviewed = proposal.getStatus() == ProposalStatus.REVIEW_PASSED && reviews
                .findFirstByProposalIdAndProposalVersion(proposal.getId(), proposal.getVersion())
                .filter(review -> review.isPassed() && review.getContentHash().equals(proposal.getContentHash()))
                .isPresent();
        if (!reviewed) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        long roomId = proposal.getRoomId();
        long reporter = complaint.getReporterMemberId();
        complaint.awaitApproval();
        proposal.awaitApproval();
        ProposalApproval approval = approvals.save(ProposalApproval.request(proposal, reporter,
                publishPolicy.expiresAt(clock.roomNow(roomId))));
        messages.postPrivate(new NewPrivateMessage(roomId, reporter, SenderKind.AGENT, MessageKind.APPROVAL_CARD,
                CARD, null, runId, approval.getId()));
        return approval;
    }

    // 방과 본인을 먼저 확인한 뒤 잠근다. 타인의 요청은 아무것도 바꾸지 못하고 존재도 알 수 없다
    private Locked lockOwn(long roomId, long memberId, long approvalId) {
        ProposalApprovalRepository.Ref ref = approvals.findRefById(approvalId)
                .filter(found -> found.getReporterMemberId() == memberId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        Long complaintId = proposals.findLinkByIdAndRoomId(ref.getProposalId(), roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND))
                .getComplaintId();
        Complaint complaint = complaints.findByIdForUpdate(complaintId).orElseThrow();
        RuleProposal proposal = proposals.findByIdForUpdate(ref.getProposalId()).orElseThrow();
        return new Locked(complaint, proposal, approvals.findByIdForUpdate(approvalId).orElseThrow());
    }

    // 만료는 PENDING에만 적용한다. 고충과 제안도 함께 끝낸다
    private void expireIfPast(Locked locked, long roomId) {
        ProposalApproval approval = locked.approval();
        Instant now = clock.roomNow(roomId);
        if (approval.getStatus() == ApprovalStatus.PENDING && publishPolicy.isPast(approval.getExpiresAt(), now)) {
            approval.expire();
            locked.complaint().expire();
            locked.proposal().expire();
        }
    }

    private void requireSameContent(int version, String contentHash, int requestedVersion, String requestedHash) {
        if (version != requestedVersion || !contentHash.equals(requestedHash)) {
            throw new ApiException(ErrorCode.APPROVAL_VERSION_MISMATCH);
        }
    }
}
