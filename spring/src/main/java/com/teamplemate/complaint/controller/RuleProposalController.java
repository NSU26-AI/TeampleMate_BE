/*
 * 고충 처리용 내부 API(A105 send_private_message, A106 규칙 초안 저장). 권한은 AGENT_SERVICE.
 *
 * 누가 부르나: AI 서버. 서비스 토큰은 InternalServiceTokenFilter가 먼저 확인한다.
 * 무엇을 부르나: PrivateReplyService, RuleProposalService. 실행 권한은 서비스가 확인한다.
 * A105만 @AgentTool이다(쓰기 도구, 한도 차감). A106은 도구가 아닌 그래프 단계다(API 명세 A106).
 */
package com.teamplemate.complaint.controller;

import com.teamplemate.complaint.dto.PrivateReplyRequest;
import com.teamplemate.complaint.dto.ProposalDraftRequest;
import com.teamplemate.complaint.dto.ProposalResponse;
import com.teamplemate.complaint.service.PrivateReplyService;
import com.teamplemate.complaint.service.RuleProposalService;
import com.teamplemate.conversation.dto.MessageResponse;
import com.teamplemate.shared.agent.AgentTool;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.HttpStatus;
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

    public RuleProposalController(PrivateReplyService privateReplies, RuleProposalService proposals) {
        this.privateReplies = privateReplies;
        this.proposals = proposals;
    }

    /** A105. Idempotency-Key는 필수지만 아직 저장하지 않는다(#23). */
    @AgentTool(name = "send_private_message", write = true, defaultReason = "본인에게 1:1 답장을 보냈습니다.")
    @PostMapping("/tools/send_private_message")
    public MessageResponse sendPrivateMessage(@RequestHeader("Idempotency-Key") @NotBlank String idempotencyKey,
            @RequestBody @Valid PrivateReplyRequest request) {
        return privateReplies.reply(Long.parseLong(request.roomId()), Long.parseLong(request.runId()),
                request.text());
    }

    /** A106. Idempotency-Key는 필수지만 아직 저장하지 않는다(#23). */
    @PostMapping("/rule-proposals")
    @ResponseStatus(HttpStatus.CREATED)
    public ProposalResponse draft(@RequestHeader("Idempotency-Key") @NotBlank String idempotencyKey,
            @RequestBody @Valid ProposalDraftRequest request) {
        return proposals.draft(request);
    }
}
