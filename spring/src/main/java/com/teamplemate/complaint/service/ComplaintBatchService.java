/*
 * 방 하나의 고충 배치: 분류, 처리 실행 생성, 초안 전·검토에서 실패한 건 재실행, 승인 만료, 끝난 실행 닫기, 승인분 재개와 게시
 * (PRD F-13·F-20, 이슈 #51, #73).
 *
 * 게시는 원칙적으로 재개된 에이전트 실행이 도구 API로 요청하고 서버가 다시 검증한다. 다만 그 실행이 게시하지
 * 못하고 끝났으면 재개할 실행이 없으므로, 이 배치가 LLM 없이 RuleVoteService.publishApproved로 직접 게시한다
 * (검토 통과, 승인, 게시 시각, 이름 검사는 도구 게시와 같다).
 *
 * 누가 부르나: ComplaintBatchScheduler.
 * 무엇을 부르나: ComplaintClassificationService, ApprovalService, RuleVoteService, agentrun의
 *              AgentRunService·AgentRunWorker, complaint의 repository, BatchTimePolicy, 방 시계(RoomClockPort),
 *              방 설정(RoomSettingsPort).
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
import com.teamplemate.complaint.entity.ProposalStatus;
import com.teamplemate.complaint.entity.RuleProposal;
import com.teamplemate.complaint.port.RoomSettingsPort;
import com.teamplemate.complaint.repository.ComplaintRepository;
import com.teamplemate.complaint.repository.ProposalApprovalRepository;
import com.teamplemate.complaint.repository.RuleProposalRepository;
import com.teamplemate.shared.port.RoomClockPort;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class ComplaintBatchService {

    private static final Logger log = LoggerFactory.getLogger(ComplaintBatchService.class);

    /**
     * 분류를 시도하는 창의 길이. 처리 시각(cutoff) 이상 cutoff + 10분 미만일 때만 분류한다.
     * 이유: 분류가 실패한 고충은 RECEIVED로 남고, cutoff는 항상 과거라 창이 없으면 1분 스케줄러가 매분
     * 다시 분류한다. 그때마다 고충 원문이 외부 LLM으로 나가므로, 형식 오류 같은 결정적 실패는 하루
     * 1,440번 넘게 반복되어 쿼터를 쓰고 원문을 불필요하게 내보낸다. 그래서 처리 시각 직후 몇 번만 재시도한다.
     * 한계: 처리 시각 뒤 10분 넘게 서버가 꺼져 있었다면 그 고충은 다음 처리 시각의 창까지 RECEIVED로 남는다.
     * 이미 분류된 고충의 실행 시작과 나머지 단계는 창과 무관하게 매번 돈다.
     */
    private static final Duration CLASSIFY_WINDOW = Duration.ofMinutes(10);

    private final ComplaintRepository complaints;
    private final RuleProposalRepository proposals;
    private final ProposalApprovalRepository approvals;
    private final ComplaintClassificationService classification;
    private final ApprovalService approvalService;
    private final RuleVoteService ruleVotes;
    private final AgentRunService runs;
    private final AgentRunWorker worker;
    private final BatchTimePolicy batchTimes;
    private final RoomClockPort clock;
    private final RoomSettingsPort settings;

    public ComplaintBatchService(ComplaintRepository complaints, RuleProposalRepository proposals,
            ProposalApprovalRepository approvals, ComplaintClassificationService classification,
            ApprovalService approvalService, RuleVoteService ruleVotes, AgentRunService runs, AgentRunWorker worker,
            BatchTimePolicy batchTimes, RoomClockPort clock, RoomSettingsPort settings) {
        this.complaints = complaints;
        this.proposals = proposals;
        this.approvals = approvals;
        this.classification = classification;
        this.approvalService = approvalService;
        this.ruleVotes = ruleVotes;
        this.runs = runs;
        this.worker = worker;
        this.batchTimes = batchTimes;
        this.clock = clock;
        this.settings = settings;
    }

    /**
     * 이 방의 고충을 지금 상태에 맞게 한 단계씩 진행한다. 여러 번 불러도 같은 처리 시각에는 실행이 늘거나,
     * 두 번 재개되거나, 투표가 두 번 열리지 않는다.
     * cutoff(가장 최근에 지난 처리 시각)까지의 접수·승인만 처리해, 접수 직후에는 팀에 꺼내지 않는다.
     */
    public void process(long roomId) {
        process(roomId, clock.roomNow(roomId));
    }

    /**
     * 주어진 시각을 "지금"으로 보고 처리한다(데모 시간 이동 A089, 이슈 #64).
     * 시각을 며칠 한 번에 옮기면 그 사이 처리 시각 직후 10분 창에서의 분류가 건너뛰어지므로,
     * 정거장마다 그 시각을 넘겨 부른다. 창 판정과 cutoff 계산은 방 시계가 아니라 넘긴 now를 쓴다.
     */
    public void process(long roomId, Instant roomNow) {
        Instant cutoff = batchTimes.lastBatchAtOrBefore(roomNow, settings.complaintBatchTime(roomId),
                clock.roomZone(roomId));
        // 창 안(cutoff 정각 포함, cutoff + 10분 미포함)에서만 분류한다. 창 밖이면 건너뛰고 아래 단계는 그대로 돈다
        if (roomNow.isBefore(cutoff.plus(CLASSIFY_WINDOW))) {
            classification.classifyDue(roomId, cutoff);
        }
        startRuns(roomId, cutoff);
        retryReviews(roomId, cutoff);
        expireApprovals(roomId);
        // 만료 처리 뒤에 읽어야 방금 만료된 고충의 실행도 같은 회차에 닫힌다
        closeEndedRuns(roomId);
        resumeApproved(roomId, cutoff);
    }

    // 분류까지 끝난 접수 고충마다 제보자 소유의 비공개 실행을 만든다. 첫 실행의 키는 고충 ID라 고충당 하나다.
    // 심각한 고충은 분류 때 RESOLVED가 되어 여기에 오지 않는다.
    // 새로 만든 실행은 커밋 뒤에 자동으로 시작된다(RunQueuedListener). 이미 있는데 아직 QUEUED면
    // 실행기 포화 등으로 시작하지 못한 것이라 다시 제출한다. 두 번 제출돼도 claim이 한 번만 시작시킨다.
    // 첫 실행이 초안을 쓰기 전에 끝나면(429 등) 고충은 RECEIVED에 남는다. 그 실행이 cutoff 전에 끝났으면
    // 재시도 실행을 만든다(이슈 #73). cutoff 뒤에 끝난 것은 다음 처리 시각까지 기다려 같은 장애의 반복을 피한다
    private void startRuns(long roomId, Instant cutoff) {
        forEachComplaint(roomId, complaints.findByRoomIdAndStatusAndCategoryIsNotNullAndCreatedAtLessThanEqualOrderById(
                roomId, ComplaintStatus.RECEIVED, cutoff), complaint -> {
                    String key = "complaint-" + complaint.getId();
                    runs.findQueued(roomId, TriggerType.COMPLAINT_BATCH, key).ifPresentOrElse(worker::execute, () -> {
                        // 이미 있으면 만들지 않고 첫 실행의 ID를 돌려준다
                        long first = runs.startPrivate(roomId, TriggerType.COMPLAINT_BATCH, key,
                                complaint.getReporterMemberId());
                        if (runs.endedBefore(first, cutoff)) {
                            startRetry(roomId, complaint, cutoff);
                        }
                    });
                });
    }

    // 검토가 429 같은 장애로 실패한 채 실행이 끝나면 고충은 REVIEWING에 남고, 제안은 DRAFT(결과 없음)나
    // REVIEW_FAILED(재작성 전)다. 그대로 두면 영구히 멈추므로 새 실행을 만든다(이슈 #73).
    // 초안을 쓴 시각이 cutoff 전인 것만 고른다. 처리 시각 직후에 실패한 검토를 1분 뒤 바로 다시 돌리면 같은
    // 장애(429)가 반복된다. 재시도 실행은 처리 시각당 하나다(startRetry).
    // HELD(재작성 한도 소진, PRD F-20 최대 2회)와 검토를 통과한 제안은 건드리지 않는다
    private void retryReviews(long roomId, Instant cutoff) {
        forEachComplaint(roomId, withProposal(roomId, ComplaintStatus.REVIEWING), complaint -> {
            RuleProposal proposal = proposalOf(complaint);
            boolean unfinished = proposal.getStatus() == ProposalStatus.DRAFT
                    || proposal.getStatus() == ProposalStatus.REVIEW_FAILED;
            boolean waitedForBatch = proposal.getDraftedAt() != null && proposal.getDraftedAt().isBefore(cutoff);
            // 초안을 쓴 실행이 아직 돌 수 있으면 그 실행에 맡긴다
            if (!unfinished || !waitedForBatch || !runs.isEnded(proposal.getAgentRunId())) {
                return;
            }
            startRetry(roomId, complaint, cutoff);
        });
    }

    // 초안 전 실패(startRuns)와 검토 실패(retryReviews)가 함께 쓰는 재시도 실행 생성. 키에 cutoff가 들어가
    // 처리 시각당 실행은 하나다. 접두사가 -retry-로 끝나 고충 1과 10이 섞이지 않는다
    private void startRetry(long roomId, Complaint complaint, Instant cutoff) {
        String prefix = "complaint-" + complaint.getId() + "-retry-";
        // 이전 처리 시각의 재시도 실행이 남아 있으면 새로 만들지 않는다. 두 실행이 같은 고충을 함께 다루게 된다.
        // 시작하지 못한(QUEUED) 것은 다시 제출하고, 도는 중이면 기다린다
        runs.findUnfinished(roomId, TriggerType.COMPLAINT_BATCH, prefix).ifPresentOrElse(
                run -> {
                    if (run.queued()) {
                        worker.execute(run.id());
                    }
                },
                // 같은 cutoff의 실행이 이미 끝났으면 startPrivate가 그 ID를 돌려줄 뿐 다시 돌지 않는다
                () -> runs.startPrivate(roomId, TriggerType.COMPLAINT_BATCH, prefix + cutoff.getEpochSecond(),
                        complaint.getReporterMemberId()));
    }

    // 승인 만료는 처리 시각과 관계없이 24시간이 지나면 적용한다
    private void expireApprovals(long roomId) {
        forEachComplaint(roomId, withProposal(roomId, ComplaintStatus.AWAITING_APPROVAL),
                complaint -> approvalService.expireIfOverdue(complaint.getRuleProposalId()));
    }

    // 거절·만료된 고충의 멈춘 실행은 재개할 일이 없어 닫는다. 이미 닫힌 실행은 closeInterrupted가 건너뛴다
    private void closeEndedRuns(long roomId) {
        forEachComplaint(roomId, withProposal(roomId, ComplaintStatus.REJECTED, ComplaintStatus.EXPIRED),
                complaint -> runs.closeInterrupted(proposalOf(complaint).getAgentRunId()));
    }

    // 승인된 고충은 승인 뒤에 처리 시각이 한 번 지나야 게시 단계로 간다(PRD F-20 "다음 고충 처리 시각에 게시").
    // 멈춘 실행이 있으면 재개해 게시하게 하고, 실행이 이미 끝났는데 APPROVED면 게시에 실패한 것이라 직접 게시한다.
    // 직접 게시가 또 실패하면 APPROVED로 남아 다음 주기에 다시 시도한다(LLM 호출 없음, 이슈 #73).
    // QUEUED·RUNNING 실행은 게시하는 중일 수 있어 건드리지 않는다
    private void resumeApproved(long roomId, Instant cutoff) {
        forEachComplaint(roomId, withProposal(roomId, ComplaintStatus.APPROVED), complaint -> {
            RuleProposal proposal = proposalOf(complaint);
            boolean due = approvals
                    .findFirstByProposalIdAndStatusOrderByIdDesc(proposal.getId(), ApprovalStatus.APPROVED)
                    .filter(approval -> !approval.getRespondedAt().isAfter(cutoff))
                    .isPresent();
            if (!due) {
                return;
            }
            // 중복 재개는 워커의 claimResume이 한 번 더 막는다.
            // 실행기가 가득 차 거절되면 실행은 INTERRUPTED로 남아 다음 주기에 다시 시도한다
            if (runs.isInterrupted(proposal.getAgentRunId())) {
                worker.resume(proposal.getAgentRunId());
            } else if (runs.isEnded(proposal.getAgentRunId())) {
                ruleVotes.publishApproved(roomId, proposal.getId());
            }
        });
    }

    // 고충 하나씩 처리한다. 하나의 예외(실행기 포화 TaskRejectedException 포함)가 다른 고충과 뒤 단계를
    // 막지 않게 여기서 잡는다. 로그에는 ID와 예외 클래스만 남긴다(메시지에 고충 내용이 섞일 수 있다)
    private void forEachComplaint(long roomId, List<Complaint> targets, Consumer<Complaint> step) {
        for (Complaint complaint : targets) {
            try {
                step.accept(complaint);
            } catch (RuntimeException e) {
                log.warn("고충 배치 처리 실패: roomId={}, complaintId={}, 예외={}", roomId, complaint.getId(),
                        e.getClass().getSimpleName());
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
