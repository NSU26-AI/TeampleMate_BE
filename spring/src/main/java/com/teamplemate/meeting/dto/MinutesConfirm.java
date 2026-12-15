/*
 * openapi MinutesConfirm. 회의록을 확정하면서 사람이 확인한 업무 후보를 알린다(A051).
 * acceptedCandidateKeys는 새 할 일로 만들 후보, existingTaskLinks는 새로 만들지 않고 기존 할 일에 잇는 후보다.
 */
package com.teamplemate.meeting.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.List;

public record MinutesConfirm(@Min(1) int version, @NotNull List<@NotBlank String> acceptedCandidateKeys,
        @NotNull List<@NotNull @Valid Link> existingTaskLinks) {

    /** 정의하지 않은 필드가 오면 거절한다(API 명세 1절). */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }

    public record Link(@NotBlank String candidateKey, @NotNull @Pattern(regexp = "[1-9][0-9]{0,17}") String taskId) {

        @JsonAnySetter
        void rejectUnknown(String name, Object value) {
            throw new IllegalArgumentException("정의되지 않은 필드입니다.");
        }
    }
}
