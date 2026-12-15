/*
 * 출석 통계 내부 도구 API(A097 get_attendance_stats). 권한은 AGENT_SERVICE.
 *
 * 누가 부르나: AI 서버. 서비스 토큰은 InternalServiceTokenFilter가 먼저 확인한다.
 * 무엇을 부르나: AttendanceStatsService. 응답은 방 전체 합계뿐이다(openapi AttendanceStats).
 * @AgentTool: agentrun의 ToolCallAspect가 실행 확인, 호출 한도, 호출 기록을 처리한다.
 */
package com.teamplemate.meeting.controller;

import com.teamplemate.meeting.dto.AttendanceStats;
import com.teamplemate.meeting.dto.AttendanceStatsRequest;
import com.teamplemate.meeting.service.AttendanceStatsService;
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
public class AttendanceStatsToolController {

    private final AttendanceStatsService stats;

    public AttendanceStatsToolController(AttendanceStatsService stats) {
        this.stats = stats;
    }

    /** A097. Idempotency-Key는 필수지만 조회라서 저장하지 않는다. */
    @AgentTool(name = "get_attendance_stats", defaultReason = "출석 통계 조회")
    @PostMapping("/get_attendance_stats")
    public AttendanceStats getAttendanceStats(
            @RequestHeader("Idempotency-Key") @NotBlank String idempotencyKey,
            @RequestBody @Valid AttendanceStatsRequest request) {
        return stats.stats(Long.parseLong(request.roomId()), request.from(), request.to());
    }
}
