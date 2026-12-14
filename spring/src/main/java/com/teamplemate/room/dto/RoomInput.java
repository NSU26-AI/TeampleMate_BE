package com.teamplemate.room.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.OffsetDateTime;
import tools.jackson.databind.annotation.JsonDeserialize;

public record RoomInput(
        @NotBlank @JsonDeserialize(using = RoomJson.Text.class) String name,
        @NotNull @JsonDeserialize(using = RoomJson.Deadline.class) OffsetDateTime deadlineAt,
        @NotBlank @JsonDeserialize(using = RoomJson.Timezone.class) String timezone,
        @NotBlank @JsonDeserialize(using = RoomJson.Text.class) String nickname,
        @NotNull @AssertTrue @JsonDeserialize(using = RoomJson.Consent.class) Boolean shareSchedule,
        @NotNull @AssertTrue @JsonDeserialize(using = RoomJson.Consent.class) Boolean acceptContributionNotice) {

    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }
}
