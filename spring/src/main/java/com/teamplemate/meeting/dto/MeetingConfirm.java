/* openapi MeetingConfirm. 채택된 시간으로 회의를 확정한다(A042). 시각은 받지 않고 투표 결과만 쓴다. */
package com.teamplemate.meeting.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;

public record MeetingConfirm(@Min(1) int version, @Size(max = 200) String location,
        List<@NotNull @NotBlank String> agendaItems) {

    /** 정의하지 않은 필드가 오면 거절한다(API 명세 1절). */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }
}
