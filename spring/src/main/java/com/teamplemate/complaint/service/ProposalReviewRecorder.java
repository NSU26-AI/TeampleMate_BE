/*
 * 검토의 앞뒤 DB 작업: 검토할 초안을 읽고(prepare), 판정을 저장한다(save).
 *
 * 누가 부르나: ProposalReviewService. 별도 빈인 이유: 같은 클래스 안에서 부르면 @Transactional이 적용되지 않는다.
 * 무엇을 부르나: agentrun의 AgentRunService, complaint의 repository, RuleProposalPolicy, ComplaintEvidenceService, 방 시계.
 */
package com.teamplemate.complaint.service;

import com.teamplemate.agentrun.entity.RunVisibility;
import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.agentrun.service.RunContext;
import com.teamplemate.complaint.dto.ProposalKeyRequest;
import com.teamplemate.complaint.dto.ReviewResultResponse;
import com.teamplemate.complaint.entity.ProposalReview;
import com.teamplemate.complaint.entity.ProposalStatus;
import com.teamplemate.complaint.entity.RuleProposal;
import com.teamplemate.complaint.port.ReviewGatewayPort.Verdict;
import com.teamplemate.complaint.repository.ComplaintRepository;
import com.teamplemate.complaint.repository.ProposalReviewRepository;
import com.teamplemate.complaint.repository.RuleProposalRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.RoomClockPort;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProposalReviewRecorder {

    // 최초 검토(attempt 0)와 재작성 2번까지. 이 attempt에서도 실패하면 HELD다(API 명세 A107)
    private static final int LAST_ATTEMPT = 2;

    private final AgentRunService runs;
    private final ComplaintRepository complaints;
    private final RuleProposalRepository proposals;
    private final ProposalReviewRepository reviews;
    private final RuleProposalPolicy policy;
    private final ComplaintEvidenceService evidences;
    private final RoomClockPort clock;

    public ProposalReviewRecorder(AgentRunService runs, ComplaintRepository complaints,
            RuleProposalRepository proposals, ProposalReviewRepository reviews, RuleProposalPolicy policy,
            ComplaintEvidenceService evidences, RoomClockPort clock) {
        this.runs = runs;
        this.complaints = complaints;
        this.proposals = proposals;
        this.reviews = reviews;
        this.policy = policy;
        this.evidences = evidences;
        this.clock = clock;
    }

    /**
     * 검토 대상.
     *
     * @param complaintId 데이터 패턴 제안이면 null
     * @param stored      이 버전을 이미 검토했으면 그 결과. 그러면 검토 에이전트를 부르지 않는다
     */
    public record Target(long roomId, long proposalId, Long complaintId, int version, String contentHash,
            String text, List<String> options, List<String> evidence, ReviewResultResponse stored) {

        // 문구와 근거가 로그에 남지 않게 한다
        @Override
        public String toString() {
            return "Target[roomId=" + roomId + ", proposalId=" + proposalId + ", version=" + version + "]";
        }
    }

    /**
     * 실행 권한과 버전을 확인하고 검토에 넘길 값을 모은다.
     *
     * @throws ApiException INVALID_RUN_CAPABILITY(실행 없음), FORBIDDEN(트리거가 아니거나 고충 제보자의 실행이 아님, 데이터 패턴 제안을 비공개 실행으로 검토),
     *                      RESOURCE_NOT_FOUND(이 방에 없는 제안), APPROVAL_VERSION_MISMATCH, INVALID_STATE
     */
    @Transactional(readOnly = true)
    public Target prepare(ProposalKeyRequest request) {
        long roomId = Long.parseLong(request.roomId());
        RunContext run = runs.requireRun(roomId, Long.parseLong(request.runId()));
        if (!policy.isAllowedTrigger(run.trigger())) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
        RuleProposal proposal = proposals.findById(Long.parseLong(request.proposalId()))
                .filter(found -> found.getRoomId() == roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        // 고충이 없는 데이터 패턴 제안은 팀 실행만 다룬다(A106과 같은 규칙). 비공개 실행이 열렸다는 사실과
        // 제안이 연결되면 고충 처리 중이라는 것이 드러난다
        if (proposal.getComplaintId() == null && run.visibility() == RunVisibility.PRIVATE) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
        // 고충에서 나온 제안은 제보자의 비공개 실행만 다룬다. 다른 실행이 알면 제보 사실이 새어 나간다
        if (proposal.getComplaintId() != null) {
            long reporter = complaints.findById(proposal.getComplaintId()).orElseThrow().getReporterMemberId();
            if (!Objects.equals(run.privateMemberId(), reporter)) {
                throw new ApiException(ErrorCode.FORBIDDEN);
            }
        }
        // 저장해 둔 해시와 비교한다. jsonb는 키 순서를 바꾸므로 근거 JSON을 다시 해시하지 않는다
        requireSameContent(proposal, request.version(), request.contentHash());
        ReviewResultResponse stored = stored(proposal);
        if (stored == null && proposal.getStatus() != ProposalStatus.DRAFT) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        return new Target(roomId, proposal.getId(), proposal.getComplaintId(), proposal.getVersion(),
                proposal.getContentHash(), proposal.getText(), proposal.getOptions(),
                evidences.sentences(proposal.getEvidenceSnapshot()), stored);
    }

    /**
     * 판정을 저장하고 제안 상태를 바꾼다. 검토하는 동안 초안이 바뀌었으면 저장하지 않는다.
     * 그사이 같은 버전의 결과가 먼저 저장됐으면 그 결과를 돌려준다.
     *
     * @throws ApiException APPROVAL_VERSION_MISMATCH, INVALID_STATE
     */
    @Transactional
    public ReviewResultResponse save(Target target, Verdict verdict) {
        // 잠금 순서는 A106과 같이 고충 행 -> 제안 행이다. 순서가 다르면 서로 기다리며 멈출 수 있다(교착)
        if (target.complaintId() != null) {
            complaints.findByIdForUpdate(target.complaintId()).orElseThrow();
        }
        RuleProposal proposal = proposals.findByIdForUpdate(target.proposalId()).orElseThrow();
        requireSameContent(proposal, target.version(), target.contentHash());
        ReviewResultResponse stored = stored(proposal);
        if (stored != null) {
            return stored;
        }
        if (proposal.getStatus() != ProposalStatus.DRAFT) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        int attempt = reviews.countByProposalIdAndPassedFalse(proposal.getId());
        ProposalReview review = reviews.save(ProposalReview.record(proposal, attempt, verdict.passed(),
                verdict.failureReasons(),
                "proposal-%d-v%d-a%d".formatted(proposal.getId(), proposal.getVersion(), attempt)));
        if (verdict.passed()) {
            proposal.markPassed(clock.roomNow(target.roomId()));
        } else {
            proposal.markFailed(attempt >= LAST_ATTEMPT);
            // HELD로 끝났으면 방 시각을 남긴다. 데이터 패턴 제안을 14일 동안 다시 올리지 않는 기준이다
            if (proposal.getStatus() == ProposalStatus.HELD) {
                proposal.close(clock.roomNow(target.roomId()));
            }
        }
        return ReviewResultResponse.of(review);
    }

    private void requireSameContent(RuleProposal proposal, int version, String contentHash) {
        if (proposal.getVersion() != version || !proposal.getContentHash().equals(contentHash)) {
            throw new ApiException(ErrorCode.APPROVAL_VERSION_MISMATCH);
        }
    }

    private ReviewResultResponse stored(RuleProposal proposal) {
        return reviews.findFirstByProposalIdAndProposalVersion(proposal.getId(), proposal.getVersion())
                .map(ReviewResultResponse::of)
                .orElse(null);
    }
}
