/*
 * 출석 통계 도구 요청 본문(openapi Operation97Request). A097 get_attendance_stats가 받는다.
 */
package com.teamplemate.meeting.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.teamplemate.shared.agent.ToolRequest;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;

/**
 * runId가 그 방의 살아 있는 실행인지는 ToolCallAspect가 확인한다. reasonSummary는 선택 항목이다.
 * from과 to는 offset이 포함된 ISO 8601이며, 종료 시각이 이 기간 안(양 끝 포함)인 완료 회의를 센다.
 */
public record AttendanceStatsRequest(
        @NotNull @Pattern(regexp = ID) String runId,
        @NotNull @Pattern(regexp = ID) String roomId,
        @NotNull Instant from,
        @NotNull Instant to,
        @Size(max = 500) String reasonSummary) implements ToolRequest {

    // 문자열 BIGINT ID. 18자리까지면 long 범위를 넘지 않는다
    private static final String ID = "[1-9][0-9]{0,17}";

    /** 정의하지 않은 필드가 오면 거절한다(API 명세 1절). 팀원 ID 같은 필드가 끼어드는 것도 막는다. */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }
}
