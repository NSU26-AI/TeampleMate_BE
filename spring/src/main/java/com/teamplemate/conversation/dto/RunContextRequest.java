/*
 * 방 전체를 대상으로 하는 내부 도구 요청 본문(openapi RunContext). A091 list_risky_tasks, A093 get_member_workload가 받는다.
 */
package com.teamplemate.conversation.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.teamplemate.shared.agent.ToolRequest;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** runId가 그 방의 살아 있는 실행인지는 ToolCallAspect가 확인한다. reasonSummary는 선택 항목이다. */
public record RunContextRequest(
        @NotNull @Pattern(regexp = ID) String runId,
        @NotNull @Pattern(regexp = ID) String roomId,
        @Size(max = 500) String reasonSummary) implements ToolRequest {

    // 문자열 BIGINT ID. 18자리까지면 long 범위를 넘지 않는다
    private static final String ID = "[1-9][0-9]{0,17}";

    /** 정의하지 않은 필드가 오면 거절한다(API 명세 1절). */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }
}
