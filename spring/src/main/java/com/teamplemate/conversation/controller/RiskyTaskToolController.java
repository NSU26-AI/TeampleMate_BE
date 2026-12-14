/*
 * 위험한 할 일 내부 도구 API(A091 list_risky_tasks). 권한은 AGENT_SERVICE.
 *
 * 누가 부르나: AI 서버. 서비스 토큰은 InternalServiceTokenFilter가 먼저 확인한다.
 * 무엇을 부르나: RiskyTaskService. 응답은 봉투 없는 배열이다(openapi Operation91Response).
 * @AgentTool: agentrun의 ToolCallAspect가 실행 확인, 호출 한도, 호출 기록을 처리한다.
 */
package com.teamplemate.conversation.controller;

import com.teamplemate.conversation.dto.RiskyTaskResponse;
import com.teamplemate.conversation.dto.RunContextRequest;
import com.teamplemate.conversation.service.RiskyTaskService;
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
public class RiskyTaskToolController {

    private final RiskyTaskService riskyTasks;

    public RiskyTaskToolController(RiskyTaskService riskyTasks) {
        this.riskyTasks = riskyTasks;
    }

    /** A091. Idempotency-Key는 필수지만 조회라서 저장하지 않는다. */
    @AgentTool(name = "list_risky_tasks", defaultReason = "위험한 할 일이 있는지 확인했습니다.")
    @PostMapping("/list_risky_tasks")
    public List<RiskyTaskResponse> listRiskyTasks(
            @RequestHeader("Idempotency-Key") @NotBlank String idempotencyKey,
            @RequestBody @Valid RunContextRequest request) {
        return riskyTasks.list(Long.parseLong(request.roomId()));
    }
}
