/*
 * 팀원 업무량 내부 도구 API(A093 get_member_workload). 권한은 AGENT_SERVICE.
 *
 * 누가 부르나: AI 서버. 서비스 토큰은 InternalServiceTokenFilter가 먼저 확인한다.
 * 무엇을 부르나: MemberWorkloadService. 응답은 봉투 없는 배열이다(openapi Operation93Response).
 * @AgentTool: agentrun의 ToolCallAspect가 실행 확인, 호출 한도, 호출 기록을 처리한다.
 */
package com.teamplemate.conversation.controller;

import com.teamplemate.conversation.dto.RunContextRequest;
import com.teamplemate.conversation.dto.WorkloadResponse;
import com.teamplemate.conversation.service.MemberWorkloadService;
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
public class WorkloadToolController {

    private final MemberWorkloadService workloads;

    public WorkloadToolController(MemberWorkloadService workloads) {
        this.workloads = workloads;
    }

    /** A093. Idempotency-Key는 필수지만 조회라서 저장하지 않는다. */
    @AgentTool(name = "get_member_workload", defaultReason = "팀원별 업무량을 확인했습니다.")
    @PostMapping("/get_member_workload")
    public List<WorkloadResponse> getMemberWorkload(
            @RequestHeader("Idempotency-Key") @NotBlank String idempotencyKey,
            @RequestBody @Valid RunContextRequest request) {
        return workloads.list(Long.parseLong(request.roomId()));
    }
}
