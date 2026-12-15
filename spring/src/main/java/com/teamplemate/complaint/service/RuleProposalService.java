/*
 * 규칙 초안 저장(A106). 에이전트가 쓴 문구를 받되, 근거 확인, 이름 금지, 상태 검사는 이 코드가 한다.
 * 16개 도구 밖의 그래프 단계라 도구 한도와 호출 기록을 쓰지 않는다(API 명세 A106, 6절).
 *
 * 누가 부르나: RuleProposalController.
 * 무엇을 부르나: agentrun의 AgentRunService, ComplaintRepository, RuleProposalRepository, MemberNamePort,
 *              RuleProposalPolicy, ComplaintEvidenceService, NextCheckScheduler, 방 시계(RoomClockPort).
 */
package com.teamplemate.complaint.service;

import com.teamplemate.agentrun.entity.RunVisibility;
import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.agentrun.service.RunContext;
import com.teamplemate.complaint.dto.ProposalDraftRequest;
import com.teamplemate.complaint.dto.ProposalResponse;
import com.teamplemate.complaint.entity.Complaint;
import com.teamplemate.complaint.entity.ComplaintCategory;
import com.teamplemate.complaint.entity.ComplaintStatus;
import com.teamplemate.complaint.entity.ProposalSource;
import com.teamplemate.complaint.entity.ProposalStatus;
import com.teamplemate.complaint.entity.RuleProposal;
import com.teamplemate.complaint.port.MemberNamePort;
import com.teamplemate.complaint.repository.ComplaintRepository;
import com.teamplemate.complaint.repository.RuleProposalRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.RoomClockPort;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RuleProposalService {

    // 새 데이터 패턴 초안을 막는 상태. 모두 시간이 지나면 막지 않는다(멈춘 초안이 방을 계속 막지 않게).
    // UNFINISHED는 쓴 지 UNFINISHED_LIFETIME 안, WAITING은 쓴 지 DATA_PATTERN_COOLDOWN 안,
    // CLOSED는 끝난 지 DATA_PATTERN_COOLDOWN 안일 때만 막는다
    private static final Set<ProposalStatus> UNFINISHED =
            EnumSet.of(ProposalStatus.DRAFT, ProposalStatus.REVIEW_FAILED);
    private static final Set<ProposalStatus> WAITING = EnumSet.of(ProposalStatus.REVIEW_PASSED,
            ProposalStatus.AWAITING_APPROVAL, ProposalStatus.APPROVED);
    private static final Set<ProposalStatus> CLOSED = EnumSet.of(ProposalStatus.PUBLISHED, ProposalStatus.HELD);
    private static final Duration DATA_PATTERN_COOLDOWN = Duration.ofDays(14);
    // 게시 쪽(RuleVoteService)도 같은 기준으로 멈춘 초안을 가려낸다
    static final Duration UNFINISHED_LIFETIME = Duration.ofHours(1);

    private final AgentRunService runs;
    private final ComplaintRepository complaints;
    private final RuleProposalRepository proposals;
    private final MemberNamePort memberNames;
    private final RuleProposalPolicy policy;
    private final ComplaintEvidenceService evidences;
    private final NextCheckScheduler schedule;
    private final RoomClockPort clock;

    public RuleProposalService(AgentRunService runs, ComplaintRepository complaints,
            RuleProposalRepository proposals, MemberNamePort memberNames, RuleProposalPolicy policy,
            ComplaintEvidenceService evidences, NextCheckScheduler schedule, RoomClockPort clock) {
        this.runs = runs;
        this.complaints = complaints;
        this.proposals = proposals;
        this.memberNames = memberNames;
        this.policy = policy;
        this.evidences = evidences;
        this.schedule = schedule;
        this.clock = clock;
    }

    /**
     * 근거 부족. 409지만 고충에 적은 UNVERIFIED는 커밋해야 해서 따로 둔다.
     * ApiException 전체를 noRollbackFor로 두지 않는 이유: 안쪽 서비스가 던진 예외는 트랜잭션을 이미
     * 롤백 전용으로 표시해, 커밋을 시도하면 원래 오류 대신 500이 된다.
     */
    static final class InsufficientEvidenceException extends ApiException {
        InsufficientEvidenceException() {
            super(ErrorCode.INVALID_STATE, "확인된 근거가 부족합니다.");
        }
    }

    /**
     * 초안을 저장한다. 처음이면 version 1, 다시 쓸 수 있는 제안(검토에 실패했거나, 이 실행이 쓰고 아직 검토
     * 결과가 없는 것, 또는 쓴 실행이 끝난 뒤에도 검토 전인 것)이 있으면 그 제안을 다시 쓴다(RuleProposal.canRewrite).
     * 고충에서 나온 초안이면 고충은 REVIEWING이 된다. 팀에는 아직 아무것도 보이지 않는다.
     *
     * @throws ApiException INVALID_RUN_CAPABILITY(실행 없음), FORBIDDEN(트리거·공개 범위·신고자가 맞지 않음),
     *                      INVALID_FIELD_COMBINATION(source와 complaintId), RESOURCE_NOT_FOUND(이 방에 없는 고충),
     *                      INVALID_STATE(분류 전·끝난 고충, 다시 쓸 수 없는 제안, 근거 부족,
     *                      데이터 패턴 제안이 진행 중(검토 전·실패는 1시간, 게시 대기는 14일까지)이거나 14일 안에 끝남),
     *                      VALIDATION_ERROR(팀원 이름), DEPENDENCY_UNAVAILABLE(이름·기록을 읽지 못함)
     */
    @Transactional(noRollbackFor = InsufficientEvidenceException.class)
    public ProposalResponse draft(ProposalDraftRequest request) {
        long roomId = Long.parseLong(request.roomId());
        long runId = Long.parseLong(request.runId());
        RunContext run = runs.requireRun(roomId, runId);
        // 고충을 접수하자마자 꺼내면 누가 말했는지 추측할 수 있다. 고충 일괄 처리와 정기 점검만 허용한다
        if (!policy.isAllowedTrigger(run.trigger())) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
        boolean fromComplaint = request.source() == ProposalSource.COMPLAINT;
        if (fromComplaint != (request.complaintId() != null)) {
            throw new ApiException(ErrorCode.INVALID_FIELD_COMBINATION);
        }
        Complaint complaint = null;
        if (fromComplaint) {
            complaint = requireOwnComplaint(roomId, Long.parseLong(request.complaintId()), run);
        } else if (run.visibility() != RunVisibility.TEAM) {
            // 비공개 실행은 고충을 다루는 중이라, "데이터에서 나온 제안"으로 위장해 승인을 건너뛰지 못하게 한다
            throw new ApiException(ErrorCode.FORBIDDEN);
        } else {
            // 고충 행처럼 잠글 대상이 없어 방 단위로 잠근다. 동시에 온 요청이 함께 통과하지 못한다
            proposals.lockDataPattern(roomId);
        }

        RuleProposal existing = (complaint != null
                ? proposals.findByComplaintId(complaint.getId())
                : proposals.findByAgentRunIdAndSource(runId, ProposalSource.DATA_PATTERN)).orElse(null);
        // 쓴 실행이 끝난 검토 전 초안은 배치가 만든 새 실행이 이어받는다(이슈 #73)
        boolean writerEnded = existing != null && runs.isEnded(existing.getAgentRunId());
        if (existing != null && !existing.canRewrite(runId, writerEnded)) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        // HOURLY 실행은 매시간 새로 생긴다. 같은 제안이 반복해서 올라오지 않게 방 전체에서 확인한다
        if (complaint == null && isDataPatternBlocked(roomId, runId)) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        // 이름 검사를 근거 확인보다 먼저 한다. 거절하는 요청은 고충 상태를 바꾸지 않는다
        rejectMemberNames(roomId, request);

        // 데이터 패턴은 할 일 지연만 다룬다(사용자 승인 2026-12-14). evidenceIds는 믿지 않고 서버가 다시 센다
        ComplaintCategory category = complaint != null ? complaint.getCategory() : ComplaintCategory.DELAY;
        var evidence = evidences.verify(roomId, category).orElse(null);
        if (evidence == null) {
            if (complaint != null) {
                complaint.markUnverified(schedule.nextCheckAt(roomId));
            }
            throw new InsufficientEvidenceException();
        }

        RuleProposal proposal;
        if (existing == null) {
            proposal = proposals.save(RuleProposal.draft(roomId, request.source(),
                    complaint == null ? null : complaint.getId(), runId, request.text(), request.options(),
                    evidence.json()));
        } else {
            proposal = existing;
            proposal.rewrite(runId, writerEnded, request.text(), request.options(), evidence.json());
        }
        proposal.drafted(clock.roomNow(roomId));
        if (complaint != null) {
            complaint.startReview(proposal.getId(), evidence.json());
        }
        return ProposalResponse.of(proposal);
    }

    private boolean isDataPatternBlocked(long roomId, long runId) {
        Instant now = clock.roomNow(roomId);
        return proposals.countBlockingDataPattern(roomId, runId, UNFINISHED, now.minus(UNFINISHED_LIFETIME),
                WAITING, CLOSED, now.minus(DATA_PATTERN_COOLDOWN)) > 0;
    }

    // 고충 행을 잠그고 읽는다. 다른 방의 고충은 존재를 숨겨 404, 신고자의 비공개 실행이 아니면 403
    private Complaint requireOwnComplaint(long roomId, long complaintId, RunContext run) {
        Complaint complaint = complaints.findByIdForUpdate(complaintId)
                .filter(found -> found.getRoomId() == roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (!Objects.equals(run.privateMemberId(), complaint.getReporterMemberId())) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
        // REVIEWING은 검토에 실패한 초안을 다시 쓰는 경우다. 분류 전에는 무엇을 확인할지 모른다
        boolean draftable = complaint.getStatus() == ComplaintStatus.RECEIVED
                || complaint.getStatus() == ComplaintStatus.UNVERIFIED
                || complaint.getStatus() == ComplaintStatus.REVIEWING;
        if (complaint.getCategory() == null || !draftable) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        return complaint;
    }

    // 팀에 보일 문구와 선택지에 이름이 있으면 거절한다(CLAUDE.md 7절). 목록을 못 읽으면 503이 그대로 나간다
    private void rejectMemberNames(long roomId, ProposalDraftRequest request) {
        List<String> texts = new ArrayList<>(request.options());
        texts.add(request.text());
        if (policy.containsMemberName(texts, memberNames.findAllNames(roomId))) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "문구에 팀원 이름이나 닉네임을 넣을 수 없습니다.");
        }
    }
}
