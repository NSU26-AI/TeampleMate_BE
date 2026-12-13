/*
 * 메시지 보내기 내부 도구 API(A099 send_message). 권한은 AGENT_SERVICE.
 *
 * 누가 부르나: AI 서버. 서비스 토큰은 InternalServiceTokenFilter가 먼저 확인한다.
 * 무엇을 부르나: FOLLOWUP은 FollowupService, SUMMARY는 MessageService.
 * @AgentTool: agentrun의 ToolCallAspect가 실행 확인, 호출 한도(쓰기 도구), 호출 기록을 처리한다.
 */
package com.teamplemate.conversation.controller;

import com.teamplemate.agentrun.service.AgentRunService;
import com.teamplemate.conversation.dto.MessageResponse;
import com.teamplemate.conversation.dto.SendMessageRequest;
import com.teamplemate.conversation.entity.Message;
import com.teamplemate.conversation.entity.MessageKind;
import com.teamplemate.conversation.entity.SenderKind;
import com.teamplemate.conversation.service.FollowupService;
import com.teamplemate.conversation.service.MessageService;
import com.teamplemate.conversation.service.NewTeamMessage;
import com.teamplemate.shared.agent.AgentTool;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/v1/tools")
public class MessageToolController {

    private final FollowupService followups;
    private final MessageService messages;
    private final AgentRunService runs;

    public MessageToolController(FollowupService followups, MessageService messages, AgentRunService runs) {
        this.followups = followups;
        this.messages = messages;
        this.runs = runs;
    }

    /** A099. Idempotency-Key는 필수지만 아직 저장하지 않는다(#23). */
    @AgentTool(name = "send_message", write = true, defaultReason = "팀 대화에 메시지를 보냈습니다.")
    @PostMapping("/send_message")
    public MessageResponse sendMessage(@RequestHeader("Idempotency-Key") @NotBlank String idempotencyKey,
            @RequestBody @Valid SendMessageRequest request) {
        request.requireValidCombination();
        long roomId = Long.parseLong(request.roomId());
        long runId = Long.parseLong(request.runId());
        Message sent = request.kind() == SendMessageRequest.Kind.FOLLOWUP
                ? followups.ask(roomId, Long.parseLong(request.memberId()), Long.parseLong(request.taskId()),
                        request.text(), runId)
                : messages.postTeam(new NewTeamMessage(roomId, SenderKind.AGENT, null, MessageKind.SUMMARY,
                        request.text(), null, runId, null));
        return MessageResponse.of(sent, runs.teamRunIds(List.of(runId)).contains(runId));
    }
}
