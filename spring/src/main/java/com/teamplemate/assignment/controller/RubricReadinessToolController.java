package com.teamplemate.assignment.controller;

import com.teamplemate.assignment.dto.ReadinessResponse;
import com.teamplemate.assignment.service.ReadinessService;
import com.teamplemate.conversation.dto.RunContextRequest;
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
public class RubricReadinessToolController {
    private final ReadinessService readiness;
    public RubricReadinessToolController(ReadinessService readiness) { this.readiness = readiness; }
    @AgentTool(name = "get_rubric_readiness", defaultReason = "평가 항목별 업무 준비 상태를 확인했습니다.")
    @PostMapping("/get_rubric_readiness")
    public ReadinessResponse get(@RequestHeader("Idempotency-Key") @NotBlank String key,
            @RequestBody @Valid RunContextRequest request) {
        return readiness.forAgent(Long.parseLong(request.roomId()));
    }
}
