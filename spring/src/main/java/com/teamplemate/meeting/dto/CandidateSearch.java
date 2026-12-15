package com.teamplemate.meeting.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.teamplemate.meeting.service.MeetingSlotCalculator.Search;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.time.LocalTime;
import java.time.OffsetDateTime;

public record CandidateSearch(@NotNull OffsetDateTime from, @NotNull OffsetDateTime to,
        @NotNull @Min(30) Integer durationMinutes,
        @NotNull @Pattern(regexp = "(?:[01][0-9]|2[0-3]):[0-5][0-9]") String dayStart,
        @NotNull @Pattern(regexp = "(?:[01][0-9]|2[0-3]):[0-5][0-9]") String dayEnd,
        @NotNull Boolean includeWeekends) {
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }

    public Search validated() {
        if (!from.isBefore(to) || durationMinutes % 30 != 0
                || !LocalTime.parse(dayStart).isBefore(LocalTime.parse(dayEnd))) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        return new Search(from.toInstant(), to.toInstant(), durationMinutes, LocalTime.parse(dayStart),
                LocalTime.parse(dayEnd), includeWeekends);
    }
}
