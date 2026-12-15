/*
 * A103 propose_meeting 요청 본문(openapi Operation103Request + 선택 항목 reasonSummary).
 */
package com.teamplemate.meeting.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.teamplemate.shared.agent.ToolRequest;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;

/**
 * @param reason      회의가 필요한 이유(최대 500자). 팀 메시지 본문에 들어간다
 * @param agendaItems 제안하는 안건. 빈 목록은 허용하고 null은 거절한다(최대 10개, 각 100자)
 */
public record ProposeMeetingRequest(
        @NotNull @Pattern(regexp = ID) String runId,
        @NotNull @Pattern(regexp = ID) String roomId,
        @NotBlank @Size(max = 500) String reason,
        @NotNull @Size(max = 10) List<@NotBlank @Size(max = 100) String> agendaItems,
        @Size(max = 500) String reasonSummary) implements ToolRequest {

    // 문자열 BIGINT ID. 18자리까지면 long 범위를 넘지 않는다
    private static final String ID = "[1-9][0-9]{0,17}";

    /** 정의하지 않은 필드가 오면 거절한다(API 명세 1절). */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }
}
