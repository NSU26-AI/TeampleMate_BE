/*
 * A101 propose_assignee의 요청 본문(openapi Operation101Request). TaskToolController가 받는다.
 * 점수 항목이 없다. 점수는 Spring이 계산하며 LLM이 보낸 숫자는 받지 않는다(CLAUDE.md 7절).
 */
package com.teamplemate.task.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.teamplemate.shared.agent.ToolRequest;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** reason은 후보에게 보여 줄 제안 이유다. reasonSummary(선택)는 에이전트 판단 기록에만 남는다. */
public record ProposeAssigneeRequest(
        @NotNull @Pattern(regexp = ID) String runId,
        @NotNull @Pattern(regexp = ID) String roomId,
        @NotNull @Pattern(regexp = ID) String taskId,
        @NotNull @Pattern(regexp = ID) String memberId,
        @NotNull @Size(min = 1) String reason,
        @Size(max = 500) String reasonSummary) implements ToolRequest {

    // 문자열 BIGINT ID. 18자리까지면 long 범위를 넘지 않는다
    private static final String ID = "[1-9][0-9]{0,17}";

    /** reasonSummary가 비면 제안 이유를 판단 기록에 쓴다. */
    @Override
    public String fallbackReason() {
        return reason;
    }

    /** score처럼 정의하지 않은 필드가 오면 거절한다(400). */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }
}
