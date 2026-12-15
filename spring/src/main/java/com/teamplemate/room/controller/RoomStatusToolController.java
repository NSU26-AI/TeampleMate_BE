/*
 * 방 상태 내부 도구 API(A090 get_room_status). 권한은 AGENT_SERVICE.
 *
 * 누가 부르나: AI 서버. 서비스 토큰은 InternalServiceTokenFilter가 먼저 확인한다.
 * 무엇을 부르나: AgentRoomStateService. 읽기 전용이라 쓰기 한도에 세지 않는다.
 * @AgentTool: ToolCallAspect가 실행 확인(방 일치 포함)과 호출 기록을 처리한다.
 */
package com.teamplemate.room.controller;

import com.teamplemate.room.dto.AgentRoomState;
import com.teamplemate.room.dto.RoomStatusRequest;
import com.teamplemate.room.service.AgentRoomStateService;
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
public class RoomStatusToolController {

    private final AgentRoomStateService state;

    public RoomStatusToolController(AgentRoomStateService state) {
        this.state = state;
    }

    /** A090. Idempotency-Key는 필수지만 조회라서 저장하지 않는다. */
    @AgentTool(name = "get_room_status", defaultReason = "방 상태 조회")
    @PostMapping("/get_room_status")
    public AgentRoomState getRoomStatus(@RequestHeader("Idempotency-Key") @NotBlank String idempotencyKey,
            @RequestBody @Valid RoomStatusRequest request) {
        return state.get(Long.parseLong(request.roomId()));
    }
}
