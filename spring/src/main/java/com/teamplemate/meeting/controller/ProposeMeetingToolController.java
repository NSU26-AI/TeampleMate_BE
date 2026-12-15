/*
 * 회의 제안 내부 도구 API(A103 propose_meeting). 권한은 AGENT_SERVICE.
 *
 * 누가 부르나: AI 서버. 서비스 토큰은 InternalServiceTokenFilter가 먼저 확인한다.
 * 무엇을 부르나: MeetingProposalService. 쓰기 도구라 ToolCallAspect가 쓰기 3회 한도에 센다.
 */
package com.teamplemate.meeting.controller;

import com.teamplemate.conversation.dto.MessageResponse;
import com.teamplemate.meeting.dto.ProposeMeetingRequest;
import com.teamplemate.meeting.service.MeetingProposalService;
import com.teamplemate.shared.agent.AgentTool;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/v1/tools")
public class ProposeMeetingToolController {

    private final MeetingProposalService proposals;

    public ProposeMeetingToolController(MeetingProposalService proposals) {
        this.proposals = proposals;
    }

    /** A103. Idempotency-Key는 필수지만 아직 저장하지 않는다(#23). */
    @AgentTool(name = "propose_meeting", write = true, defaultReason = "회의를 제안했습니다.")
    @PostMapping("/propose_meeting")
    public MessageResponse proposeMeeting(@RequestHeader("Idempotency-Key") @NotBlank String idempotencyKey,
            @RequestBody @Valid ProposeMeetingRequest request) {
        return proposals.propose(Long.parseLong(request.roomId()), Long.parseLong(request.runId()),
                request.reason(), request.agendaItems());
    }
}
