/*
 * 고충 처리용 내부 API(A105 send_private_message, A106 규칙 초안 저장, A107 독립 검토, A108 승인 대기, A104 규칙 투표). 권한은 AGENT_SERVICE.
 *
 * 누가 부르나: AI 서버. 서비스 토큰은 InternalServiceTokenFilter가 먼저 확인한다.
 * 무엇을 부르나: PrivateReplyService, RuleProposalService, ProposalReviewService, ApprovalService, RuleVoteService. 실행 권한은 서비스가 확인한다.
 * A104·A105(쓰기 도구)와 A107(review_proposal, 읽기 도구)은 @AgentTool이라 한도를 차감한다.
 * A106과 A108은 도구가 아닌 그래프 단계다(API 명세 A106).
 */
package com.teamplemate.complaint.controller;

import com.teamplemate.complaint.dto.ApprovalResponseDto;
import com.teamplemate.complaint.dto.PrivateReplyRequest;
import com.teamplemate.complaint.dto.ProposalDraftRequest;
import com.teamplemate.complaint.dto.ProposalKeyRequest;
import com.teamplemate.complaint.dto.ProposalResponse;
import com.teamplemate.complaint.dto.ReviewResultResponse;
import com.teamplemate.complaint.service.ApprovalService;
import com.teamplemate.complaint.service.PrivateReplyService;
import com.teamplemate.complaint.service.ProposalReviewService;
import com.teamplemate.complaint.service.RuleProposalService;
import com.teamplemate.complaint.service.RuleVoteService;
import com.teamplemate.conversation.dto.MessageResponse;
import com.teamplemate.shared.agent.AgentTool;
import com.teamplemate.shared.dto.VoteResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/v1")
public class RuleProposalController {

    private final PrivateReplyService privateReplies;
    private final RuleProposalService proposals;

    private final ProposalReviewService reviews;

    private final ApprovalService approvals;

    private final RuleVoteService ruleVotes;

    public RuleProposalController(PrivateReplyService privateReplies, RuleProposalService proposals,
            ProposalReviewService reviews, ApprovalService approvals, RuleVoteService ruleVotes) {
        this.ruleVotes = ruleVotes;
        this.approvals = approvals;
        this.reviews = reviews;
        this.privateReplies = privateReplies;
        this.proposals = proposals;
    }

    /** A105. Idempotency-Key는 필수지만 아직 저장하지 않는다(#23). */
    @AgentTool(name = "send_private_message", write = true, keepsAiReason = false,
            defaultReason = "본인에게 1:1 답장을 보냈습니다.")
    @PostMapping("/tools/send_private_message")
    public MessageResponse sendPrivateMessage(@RequestHeader("Idempotency-Key") @NotBlank String idempotencyKey,
            @RequestBody @Valid PrivateReplyRequest request) {
        return privateReplies.reply(Long.parseLong(request.roomId()), Long.parseLong(request.runId()),
                request.text());
    }

    /** A104. 검토·승인·시각·이름은 서비스가 확인한다. Idempotency-Key는 필수지만 아직 저장하지 않는다(#23). */
    @AgentTool(name = "create_rule_vote", write = true, keepsAiReason = false,
            defaultReason = "팀 규칙 투표를 열었습니다.")
    @PostMapping("/tools/create_rule_vote")
    public VoteResponse createRuleVote(@RequestHeader("Idempotency-Key") @NotBlank String idempotencyKey,
            @RequestBody @Valid ProposalKeyRequest request) {
        return ruleVotes.publish(request);
    }

    /** A106. Idempotency-Key는 필수지만 아직 저장하지 않는다(#23). */
    @PostMapping("/rule-proposals")
    @ResponseStatus(HttpStatus.CREATED)
    public ProposalResponse draft(@RequestHeader("Idempotency-Key") @NotBlank String idempotencyKey,
            @RequestBody @Valid ProposalDraftRequest request) {
        return proposals.draft(request);
    }

    /**
     * A107. 검토 에이전트를 하위 에이전트로 부르는 도구라 8회 예산에는 들고 쓰기 3회에는 들지 않는다(API 명세 6절).
     * Idempotency-Key는 필수지만 아직 저장하지 않는다(#23). 같은 버전의 재요청은 저장된 결과를 돌려준다.
     */
    @AgentTool(name = "review_proposal", keepsAiReason = false,
            defaultReason = "규칙 초안을 독립 검토에 맡겼습니다.")
    @PostMapping("/rule-proposals/{proposalId}/reviews")
    public ReviewResultResponse review(@PathVariable long proposalId,
            @RequestHeader("Idempotency-Key") @NotBlank String idempotencyKey,
            @RequestBody @Valid ProposalKeyRequest request) {
        return reviews.review(proposalId, request);
    }

    /** A108. Idempotency-Key는 필수지만 아직 저장하지 않는다(#23). */
    @PostMapping("/rule-proposals/{proposalId}/approval-requests")
    @ResponseStatus(HttpStatus.CREATED)
    public ApprovalResponseDto requestApproval(@PathVariable long proposalId,
            @RequestHeader("Idempotency-Key") @NotBlank String idempotencyKey,
            @RequestBody @Valid ProposalKeyRequest request) {
        return approvals.request(proposalId, request);
    }
}
