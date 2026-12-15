/*
 * 검토와 승인을 확인하고 팀 규칙 투표를 연다(A104 create_rule_vote, F-13·F-20).
 * 검토, 승인, 게시 시각, 이름 금지는 요청 값이 아니라 저장된 기록으로 이 코드가 확인한다(CLAUDE.md 7절).
 *
 * 누가 부르나: RuleProposalController(publish), ComplaintBatchService(publishApproved: 승인받았는데 재개한 실행이
 *              게시하지 못하고 끝난 건, 이슈 #73).
 * 무엇을 부르나: agentrun의 AgentRunService, conversation의 MessageService, complaint의 repository,
 *              RuleProposalPolicy, RulePublishPolicy, BatchTimePolicy, MemberNamePort, RoomSettingsPort,
 *              RuleVotePort(투표 엔진, A 도메인), 방 시계(RoomClockPort).
 *
 * 잠금 순서는 A106~A108과 같이 고충 -> 제안이다. 순서가 다르면 서로 기다리며 멈출 수 있다(교착).
 */
package com.teamplemate.complaint.service;

import com.teamplemate.agentrun.entity.RunVisibility;
import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.agentrun.service.RunContext;
import com.teamplemate.complaint.dto.ProposalKeyRequest;
import com.teamplemate.complaint.entity.Complaint;
import com.teamplemate.complaint.entity.ProposalApproval;
import com.teamplemate.complaint.entity.ProposalSource;
import com.teamplemate.complaint.entity.ProposalStatus;
import com.teamplemate.complaint.entity.RuleProposal;
import com.teamplemate.complaint.port.MemberNamePort;
import com.teamplemate.complaint.port.RoomSettingsPort;
import com.teamplemate.complaint.port.RuleVotePort;
import com.teamplemate.complaint.repository.ComplaintRepository;
import com.teamplemate.complaint.repository.ProposalApprovalRepository;
import com.teamplemate.complaint.repository.ProposalReviewRepository;
import com.teamplemate.complaint.repository.RuleProposalRepository;
import com.teamplemate.conversation.entity.MessageKind;
import com.teamplemate.conversation.entity.SenderKind;
import com.teamplemate.conversation.service.MessageService;
import com.teamplemate.conversation.service.NewTeamMessage;
import com.teamplemate.shared.dto.VoteResponse;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.OpenedVote;
import com.teamplemate.shared.port.RoomClockPort;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RuleVoteService {

    // 규칙 투표를 받는 시간(task-8-brief)
    private static final Duration VOTE_DURATION = Duration.ofHours(24);
    // 팀 대화에 남기는 문구. 고충과 데이터 패턴이 똑같아야 출처를 추측할 수 없다
    private static final String ANNOUNCEMENT = "새 팀 규칙 투표가 열렸어요.";

    private final AgentRunService runs;
    private final ComplaintRepository complaints;
    private final RuleProposalRepository proposals;
    private final ProposalReviewRepository reviews;
    private final ProposalApprovalRepository approvals;
    private final RuleProposalPolicy draftPolicy;
    private final RulePublishPolicy publishPolicy;
    private final BatchTimePolicy batchTimes;
    private final MemberNamePort memberNames;
    private final RoomSettingsPort settings;
    private final RuleVotePort votes;
    private final MessageService messages;
    private final RoomClockPort clock;

    public RuleVoteService(AgentRunService runs, ComplaintRepository complaints, RuleProposalRepository proposals,
            ProposalReviewRepository reviews, ProposalApprovalRepository approvals, RuleProposalPolicy draftPolicy,
            RulePublishPolicy publishPolicy, BatchTimePolicy batchTimes, MemberNamePort memberNames,
            RoomSettingsPort settings, RuleVotePort votes, MessageService messages, RoomClockPort clock) {
        this.runs = runs;
        this.complaints = complaints;
        this.proposals = proposals;
        this.reviews = reviews;
        this.approvals = approvals;
        this.draftPolicy = draftPolicy;
        this.publishPolicy = publishPolicy;
        this.batchTimes = batchTimes;
        this.memberNames = memberNames;
        this.settings = settings;
        this.votes = votes;
        this.messages = messages;
        this.clock = clock;
    }

    /**
     * 조건을 모두 통과하면 투표를 열고 팀에 알린 뒤 제안(과 고충)을 PUBLISHED로 바꾼다.
     * 어느 단계에서 실패해도 함께 롤백된다.
     *
     * 게시할 수 있는 실행은 같은 방의 고충 처리·정기 점검 실행 중 팀(TEAM) 실행이거나, 고충에서 나온
     * 제안이면 제보자 본인의 비공개 실행이다. 다른 팀원의 비공개 실행이 게시하면 그 팀원의 1:1 판단 기록에
     * 남의 고충 처리 흔적이 남는다.
     *
     * @throws ApiException INVALID_RUN_CAPABILITY(실행 없음), FORBIDDEN(허용하지 않는 트리거나 남의 비공개 실행),
     *                      RESOURCE_NOT_FOUND(이 방에 없는 제안), APPROVAL_VERSION_MISMATCH,
     *                      INVALID_STATE(검토·승인 기록 없음, 배치 시각 전, 이미 게시함,
     *                      살아 있거나 게시된 더 새로운 데이터 패턴 제안이 있음),
     *                      VALIDATION_ERROR(팀원 이름), DEPENDENCY_UNAVAILABLE(이름 목록·투표 엔진)
     */
    @Transactional
    public VoteResponse publish(ProposalKeyRequest request) {
        long roomId = Long.parseLong(request.roomId());
        long proposalId = Long.parseLong(request.proposalId());
        RunContext run = runs.requireRun(roomId, Long.parseLong(request.runId()));
        // 접수 직후에 게시하면 누가 말했는지 추측할 수 있다
        if (!draftPolicy.isAllowedTrigger(run.trigger())) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }

        // 잠금 순서를 지키려고 제안을 읽기 전에 연결된 고충부터 잠근다
        Long complaintId = proposals.findLinkByIdAndRoomId(proposalId, roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND))
                .getComplaintId();
        Complaint complaint = complaintId == null
                ? null
                : complaints.findByIdForUpdate(complaintId).orElseThrow();
        // 비공개 실행은 그 소유자의 고충만 다룬다. 데이터 패턴 제안은 팀 실행만 게시한다
        if (run.visibility() == RunVisibility.PRIVATE && (complaint == null
                || !Objects.equals(run.privateMemberId(), complaint.getReporterMemberId()))) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
        if (complaint == null) {
            // 새 데이터 패턴 초안 저장(A106)과 겹치지 않게 같은 방 잠금을 먼저 잡는다
            proposals.lockDataPattern(roomId);
        }
        // 동시에 온 두 번째 요청은 여기서 기다린 뒤 PUBLISHED를 읽고 거절된다
        RuleProposal proposal = proposals.findByIdForUpdate(proposalId).orElseThrow();
        if (proposal.getVersion() != request.version() || !proposal.getContentHash().equals(request.contentHash())) {
            throw new ApiException(ErrorCode.APPROVAL_VERSION_MISMATCH);
        }
        return openVote(roomId, proposal, complaint);
    }

    /**
     * 승인받은 고충 제안을 에이전트 실행 없이 게시한다(이슈 #73). 재개한 실행이 게시하지 못하고 끝나면
     * 다시 재개할 실행이 없어 배치가 직접 부른다. LLM은 부르지 않는다.
     * publish와 비교해 빠지는 것은 실행 검사(실행 존재·트리거·공개 범위)와 요청의 version·해시 대조뿐이다.
     * 잠금 순서(고충 -> 제안)와 검토 통과, 제보자 승인, 게시 시각, 팀원 이름 검사는 같다. 검토와 승인은
     * 지금 저장된 version·해시의 기록만 인정한다. 실행이 끝났는지는 부르는 쪽이 확인한다.
     *
     * @throws ApiException RESOURCE_NOT_FOUND(이 방에 없는 제안), INVALID_STATE(고충 제안이 아님, 검토·승인
     *                      기록 없음, 배치 시각 전, 이미 게시함), VALIDATION_ERROR(팀원 이름),
     *                      DEPENDENCY_UNAVAILABLE(이름 목록·투표 엔진)
     */
    @Transactional
    public VoteResponse publishApproved(long roomId, long proposalId) {
        Long complaintId = proposals.findLinkByIdAndRoomId(proposalId, roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND))
                .getComplaintId();
        // 제보자 승인이 없는 데이터 패턴 제안은 이 경로로 게시하지 않는다
        if (complaintId == null) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        Complaint complaint = complaints.findByIdForUpdate(complaintId).orElseThrow();
        return openVote(roomId, proposals.findByIdForUpdate(proposalId).orElseThrow(), complaint);
    }

    // 게시의 공통 본문. 부르는 쪽이 트랜잭션 안에서 고충(있으면)과 제안 행을 잠그고 부른다.
    // complaint는 데이터 패턴 제안이면 null이다
    private VoteResponse openVote(long roomId, RuleProposal proposal, Complaint complaint) {
        Instant now = clock.roomNow(roomId);
        requirePublishable(proposal, complaint, now);
        rejectMemberNames(roomId, proposal);

        OpenedVote vote = votes.open(roomId, proposal.getId(), proposal.getText(), proposal.getOptions(),
                now.plus(VOTE_DURATION));
        // 실행 ID를 남기지 않는다. 판단 기록으로 고충에서 나온 제안인지 알 수 있으면 안 된다
        messages.postTeam(new NewTeamMessage(roomId, SenderKind.AGENT, null, MessageKind.VOTE, ANNOUNCEMENT, null,
                null, vote.voteId()));
        proposal.publish(vote.voteId());
        proposal.close(now);
        if (complaint != null) {
            complaint.publish();
        }
        return VoteResponse.opened(roomId, "TEAM_RULE", proposal.getText(), vote);
    }

    // 저장된 검토·승인 기록과 배치 시각을 확인한다. 하나라도 맞지 않으면 INVALID_STATE
    private void requirePublishable(RuleProposal proposal, Complaint complaint, Instant now) {
        boolean reviewed = reviews
                .findFirstByProposalIdAndProposalVersion(proposal.getId(), proposal.getVersion())
                .filter(review -> review.isPassed() && review.getContentHash().equals(proposal.getContentHash()))
                .isPresent();
        // 해시가 다른 승인은 다른 내용에 대한 동의이므로 없는 것으로 본다
        ProposalApproval approval = approvals
                .findByProposalIdAndProposalVersion(proposal.getId(), proposal.getVersion())
                .filter(found -> found.getContentHash().equals(proposal.getContentHash()))
                .orElse(null);
        // 저장 상태(entity)와 게시 정책의 상태(service)는 이름이 같은 별도 enum이다
        ApprovalStatus consent = approval == null ? null : ApprovalStatus.valueOf(approval.getStatus().name());
        boolean published = proposal.getStatus() == ProposalStatus.PUBLISHED;
        // 기록과 함께 상태도 게시 직전 상태여야 한다
        ProposalStatus ready = complaint != null ? ProposalStatus.APPROVED : ProposalStatus.REVIEW_PASSED;
        if (!publishPolicy.canPublish(reviewed, complaint != null, consent, published)
                || proposal.getStatus() != ready) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        // 더 새로운 데이터 패턴 제안이 살아 있거나 이미 게시됐으면 멈춰 있던 옛 제안은 올리지 않는다.
        // 보류·거절·만료됐거나 1시간 넘게 검토를 끝내지 못한 새 제안은 옛 제안을 막지 않는다
        if (complaint == null && proposals.countSupersedingDataPattern(proposal.getRoomId(), proposal.getId(),
                now.minus(RuleProposalService.UNFINISHED_LIFETIME)) > 0) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }

        // 고충 제안은 승인 응답 시각, 데이터 패턴 제안은 검토 통과 시각 뒤의 첫 배치부터 게시한다
        Instant base = complaint != null ? approval.getRespondedAt() : proposal.getPassedAt();
        long roomId = proposal.getRoomId();
        if (base == null || now.isBefore(batchTimes.firstBatchAtOrAfter(base, settings.complaintBatchTime(roomId),
                clock.roomZone(roomId)))) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
    }

    // 초안을 쓴 뒤 이름이 바뀌었을 수 있어 게시할 때 다시 검사한다. 목록을 못 읽으면 503이 그대로 나간다
    private void rejectMemberNames(long roomId, RuleProposal proposal) {
        List<String> texts = new ArrayList<>(proposal.getOptions());
        texts.add(proposal.getText());
        if (draftPolicy.containsMemberName(texts, memberNames.findAllNames(roomId))) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "문구에 팀원 이름이나 닉네임을 넣을 수 없습니다.");
        }
    }
}
