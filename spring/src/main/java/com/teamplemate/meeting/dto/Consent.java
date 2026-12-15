/* openapi Consent. 녹음 동의는 true만 보낼 수 있다(동의 철회는 이 API에 없다). */
package com.teamplemate.meeting.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;

public record Consent(@NotNull @AssertTrue Boolean consent) {

    /** 정의하지 않은 필드가 오면 거절한다(API 명세 1절). */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }
}
