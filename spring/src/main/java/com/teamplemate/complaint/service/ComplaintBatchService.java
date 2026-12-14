/*
 * 방 하나의 고충 배치: 분류, 처리 실행 생성, 승인 만료, 끝난 실행 닫기, 승인분 재개(PRD F-13·F-20, 이슈 #51).
 * 여기서는 게시하지 않는다. 게시는 재개된 에이전트 실행이 도구 API로 요청하고 서버가 다시 검증한다.
 *
 * 누가 부르나: ComplaintBatchScheduler.
 * 무엇을 부르나: ComplaintClassificationService, ApprovalService, agentrun의 AgentRunService·AgentRunWorker,
 *              complaint의 repository, BatchTimePolicy, 방 시계(RoomClockPort), 방 설정(RoomSettingsPort).
 *
 * 이 클래스에는 @Transactional을 두지 않는다. 이유는 두 가지다.
 *  - 분류의 AI 호출이 길어 그동안 DB 연결을 붙잡지 않는다.
 *  - 고충 행을 잠근 채 closeInterrupted(실행 행 잠금)를 부르면 A108(실행 -> 고충)과 교착한다.
 * 단계마다 부르는 서비스가 각자 트랜잭션을 열고, 다시 불려도 결과가 같아 중간에 실패하면 다음 주기에 이어진다.
 */
package com.teamplemate.complaint.service;

import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.agentrun.service.AgentRunWorker;
import com.teamplemate.agentrun.service.TriggerType;
import com.teamplemate.complaint.entity.ApprovalStatus;
import com.teamplemate.complaint.entity.Complaint;
import com.teamplemate.complaint.entity.ComplaintStatus;
import com.teamplemate.complaint.entity.RuleProposal;
import com.teamplemate.complaint.port.RoomSettingsPort;
import com.teamplemate.complaint.repository.ComplaintRepository;
import com.teamplemate.complaint.repository.ProposalApprovalRepository;
import com.teamplemate.complaint.repository.RuleProposalRepository;
import com.teamplemate.shared.port.RoomClockPort;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.stereotype.Service;

@Service
public class ComplaintBatchService {

    private static final Logger log = LoggerFactory.getLogger(ComplaintBatchService.class);

    private final ComplaintRepository complaints;
    private final RuleProposalRepository proposals;
    private final ProposalApprovalRepository approvals;
    private final ComplaintClassificationService classification;
    private final ApprovalService approvalService;
    private final AgentRunService runs;
    private final AgentRunWorker worker;
    private final BatchTimePolicy batchTimes;
    private final RoomClockPort clock;
    private final RoomSettingsPort settings;

    public ComplaintBatchService(ComplaintRepository complaints, RuleProposalRepository proposals,
            ProposalApprovalRepository approvals, ComplaintClassificationService classification,
            ApprovalService approvalService, AgentRunService runs, AgentRunWorker worker,
            BatchTimePolicy batchTimes, RoomClockPort clock, RoomSettingsPort settings) {
        this.complaints = complaints;
        this.proposals = proposals;
        this.approvals = approvals;
        this.classification = classification;
        this.approvalService = approvalService;
        this.runs = runs;
        this.worker = worker;
        this.batchTimes = batchTimes;
        this.clock = clock;
        this.settings = settings;
    }

    /**
     * 이 방의 고충을 지금 상태에 맞게 한 단계씩 진행한다. 여러 번 불러도 실행이 늘거나 두 번 재개되지 않는다.
     * cutoff(가장 최근에 지난 처리 시각)까지의 접수·승인만 처리해, 접수 직후에는 팀에 꺼내지 않는다.
     */
    public void process(long roomId) {
        Instant cutoff = batchTimes.lastBatchAtOrBefore(clock.roomNow(roomId), settings.complaintBatchTime(roomId),
                clock.roomZone(roomId));
        classification.classifyDue(roomId, cutoff);
        startRuns(roomId, cutoff);
        expireApprovals(roomId);
        // 만료 처리 뒤에 읽어야 방금 만료된 고충의 실행도 같은 회차에 닫힌다
        closeEndedRuns(roomId);
        resumeApproved(roomId, cutoff);
    }

    // 분류까지 끝난 접수 고충마다 제보자 소유의 비공개 실행을 만든다. 키가 고충 ID라 고충당 하나다.
    // 심각한 고충은 분류 때 RESOLVED가 되어 여기에 오지 않는다
    private void startRuns(long roomId, Instant cutoff) {
        for (Complaint complaint : complaints.findByRoomIdAndStatusAndCategoryIsNotNullAndCreatedAtLessThanEqualOrderById(
                roomId, ComplaintStatus.RECEIVED, cutoff)) {
            runs.startPrivate(roomId, TriggerType.COMPLAINT_BATCH, "complaint-" + complaint.getId(),
                    complaint.getReporterMemberId());
        }
    }

    // 승인 만료는 처리 시각과 관계없이 24시간이 지나면 적용한다
    private void expireApprovals(long roomId) {
        for (Complaint complaint : withProposal(roomId, ComplaintStatus.AWAITING_APPROVAL)) {
            approvalService.expireIfOverdue(complaint.getRuleProposalId());
        }
    }

    // 거절·만료된 고충의 멈춘 실행은 재개할 일이 없어 닫는다. 이미 닫힌 실행은 closeInterrupted가 건너뛴다
    private void closeEndedRuns(long roomId) {
        for (Complaint complaint : withProposal(roomId, ComplaintStatus.REJECTED, ComplaintStatus.EXPIRED)) {
            runs.closeInterrupted(proposalOf(complaint).getAgentRunId());
        }
    }

    // 승인된 고충은 승인 뒤에 처리 시각이 한 번 지나야 재개한다(PRD F-20 "다음 고충 처리 시각에 게시")
    private void resumeApproved(long roomId, Instant cutoff) {
        for (Complaint complaint : withProposal(roomId, ComplaintStatus.APPROVED)) {
            RuleProposal proposal = proposalOf(complaint);
            boolean due = approvals
                    .findFirstByProposalIdAndStatusOrderByIdDesc(proposal.getId(), ApprovalStatus.APPROVED)
                    .filter(approval -> !approval.getRespondedAt().isAfter(cutoff))
                    .isPresent();
            // 이미 재개했거나 끝난 실행은 건너뛴다. 중복 재개는 워커의 claimResume이 한 번 더 막는다
            if (!due || !runs.isInterrupted(proposal.getAgentRunId())) {
                continue;
            }
            try {
                worker.resume(proposal.getAgentRunId());
            } catch (TaskRejectedException e) {
                // 실행기가 가득 찼다. 실행은 INTERRUPTED로 남아 다음 주기에 다시 시도한다
                log.warn("고충 실행 재개 거절: roomId={}, runId={}", roomId, proposal.getAgentRunId());
            }
        }
    }

    // 주어진 상태의 고충 중 제안이 연결된 것. 정상 흐름에서는 검토를 시작할 때 연결되지만(Complaint.startReview),
    // 컬럼은 null을 허용하므로 어긋난 행 하나가 방 전체의 배치를 멈추지 않게 건너뛴다
    private List<Complaint> withProposal(long roomId, ComplaintStatus... statuses) {
        return complaints.findByRoomIdAndStatusInOrderById(roomId, List.of(statuses)).stream()
                .filter(complaint -> complaint.getRuleProposalId() != null)
                .toList();
    }

    private RuleProposal proposalOf(Complaint complaint) {
        return proposals.findById(complaint.getRuleProposalId()).orElseThrow();
    }
}
