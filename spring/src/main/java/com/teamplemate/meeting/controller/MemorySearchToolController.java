/*
 * 회의 기억 검색 내부 도구 API(A096 search_memory). 권한은 AGENT_SERVICE.
 *
 * 누가 부르나: AI 서버. 서비스 토큰은 InternalServiceTokenFilter가 먼저 확인한다.
 * 무엇을 부르나: MemorySearchService. 응답은 MemoryHit 배열이다(openapi Operation96Response).
 * @AgentTool: agentrun의 ToolCallAspect가 실행 확인(runId와 roomId 일치), 호출 한도, 호출 기록을 처리한다.
 */
package com.teamplemate.meeting.controller;

import com.teamplemate.meeting.dto.MemoryHit;
import com.teamplemate.meeting.dto.MemorySearchRequest;
import com.teamplemate.meeting.service.MemorySearchService;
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
public class MemorySearchToolController {

    private final MemorySearchService search;

    public MemorySearchToolController(MemorySearchService search) {
        this.search = search;
    }

    /** A096. Idempotency-Key는 필수지만 조회라서 저장하지 않는다. */
    @AgentTool(name = "search_memory", write = false, defaultReason = "회의 기억 검색")
    @PostMapping("/search_memory")
    public List<MemoryHit> searchMemory(
            @RequestHeader("Idempotency-Key") @NotBlank String idempotencyKey,
            @RequestBody @Valid MemorySearchRequest request) {
        return search.search(Long.parseLong(request.roomId()), request.query(), request.effectiveLimit());
    }
}
