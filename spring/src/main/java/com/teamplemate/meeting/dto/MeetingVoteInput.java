/* openapi MeetingVoteInput. 후보 1~3개로 회의 시간 투표를 연다(A041). */
package com.teamplemate.meeting.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;

public record MeetingVoteInput(
        @NotEmpty @Size(max = 3) List<@NotNull @Pattern(regexp = "[1-9][0-9]{0,17}") String> candidateIds,
        @NotNull Instant closesAt) {

    /** 정의하지 않은 필드가 오면 거절한다(API 명세 1절). */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }
}
