package com.teamplemate.meeting.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.List;

public record MeetingInput(List<@NotBlank String> agendaItems,
        @NotNull List<@NotNull @Pattern(regexp = "[1-9][0-9]{0,18}")
                @DecimalMax("9223372036854775807") String> expectedMemberIds) {

    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }
}
