package com.teamplemate.room.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.teamplemate.room.entity.Room;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

public record RoomPhaseInput(@NotNull @Min(1) Integer version, @NotNull Room.Phase phase) {
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }
}
