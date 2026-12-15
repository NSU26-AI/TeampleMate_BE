/*
 * COMPLAINT_BATCH 실행의 문맥 제공자: 처리할 고충의 번호, 유형, 최소 요약을 AI에 넘긴다(이슈 #51).
 * 승인된 고충(재개)이면 게시 요청에 필요한 제안 번호·버전·내용 해시도 넘긴다.
 *
 * 누가 부르나: AgentRunService.claim, claimResume. 무엇을 부르나: complaint의 repository.
 *
 * 원문과 제보자 정보는 넣지 않는다. 에이전트에게는 유형과 요약만 준다(CLAUDE.md 7절, ERD "익명 고충").
 */
package com.teamplemate.complaint.service;

import com.teamplemate.agentrun.service.TriggerContextProvider;
import com.teamplemate.agentrun.service.TriggerType;
import com.teamplemate.complaint.entity.Complaint;
import com.teamplemate.complaint.entity.ComplaintStatus;
import com.teamplemate.complaint.entity.RuleProposal;
import com.teamplemate.complaint.repository.ComplaintRepository;
import com.teamplemate.complaint.repository.RuleProposalRepository;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class ComplaintContextProvider implements TriggerContextProvider {

    // ComplaintBatchService가 만드는 트리거 키. 괄호 안이 고충 ID다. 18자리까지만 받아 long 범위를 넘지 않는다.
    // 검토에 실패해 다시 만든 실행은 -retry-{처리 시각}이 붙는다(이슈 #73)
    private static final Pattern KEY = Pattern.compile("complaint-(\\d{1,18})(?:-retry-\\d{1,18})?");

    private final ComplaintRepository complaints;
    private final RuleProposalRepository proposals;

    public ComplaintContextProvider(ComplaintRepository complaints, RuleProposalRepository proposals) {
        this.complaints = complaints;
        this.proposals = proposals;
    }

    @Override
    public boolean supports(TriggerType trigger) {
        return trigger == TriggerType.COMPLAINT_BATCH;
    }

    /**
     * @return {complaintId, category, summary}, APPROVED면 {proposalId, proposalVersion, contentHash} 추가.
     *         키 형식이 다르거나, 다른 방이거나, 없거나, 분류 전이거나,
     *         APPROVED인데 제안이 없으면 빈 맵
     */
    @Override
    @Transactional(readOnly = true)
    public Map<String, String> contextFor(long roomId, String triggerKey) {
        Matcher key = KEY.matcher(triggerKey);
        if (!key.matches()) {
            return Map.of();
        }
        Complaint complaint = complaints.findById(Long.parseLong(key.group(1)))
                .filter(found -> found.getRoomId() == roomId && found.getCategory() != null)
                .orElse(null);
        if (complaint == null) {
            return Map.of();
        }
        Map<String, String> context = new LinkedHashMap<>();
        context.put("complaintId", String.valueOf(complaint.getId()));
        context.put("category", complaint.getCategory().name());
        context.put("summary", complaint.getSummary());
        if (complaint.getStatus() == ComplaintStatus.APPROVED) {
            // 승인 뒤에 내용을 바꾸면 승인이 무효라, 지금 제안의 값이 곧 승인받은 값이다
            RuleProposal proposal = Optional.ofNullable(complaint.getRuleProposalId())
                    .flatMap(proposals::findById)
                    .orElse(null);
            // 게시에 필요한 값 없이 재개 문맥을 주지 않는다. 계약대로 예외 대신 빈 맵이다
            if (proposal == null) {
                return Map.of();
            }
            context.put("proposalId", String.valueOf(proposal.getId()));
            context.put("proposalVersion", String.valueOf(proposal.getVersion()));
            context.put("contentHash", proposal.getContentHash());
        }
        return context;
    }
}
