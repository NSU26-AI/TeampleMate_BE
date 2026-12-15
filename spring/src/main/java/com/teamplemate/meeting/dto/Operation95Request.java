package com.teamplemate.meeting.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.teamplemate.shared.agent.ToolRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

public record Operation95Request(
        @NotNull @Pattern(regexp = "[1-9][0-9]{0,18}") @DecimalMax("9223372036854775807") String roomId,
        @NotNull @Pattern(regexp = "[1-9][0-9]{0,18}") @DecimalMax("9223372036854775807") String runId,
        @NotNull @Pattern(regexp = "[1-9][0-9]{0,18}") @DecimalMax("9223372036854775807") String meetingId,
        @NotNull @Valid CandidateSearch search) implements ToolRequest {

    @Override public String reasonSummary() { return null; }

    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }
}
