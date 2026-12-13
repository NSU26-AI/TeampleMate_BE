/*
 * A062 단계 완료·취소의 요청 본문(openapi StepCheck). TaskController가 받는다.
 */
package com.teamplemate.task.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import tools.jackson.databind.annotation.JsonDeserialize;

public record StepCheck(
        @NotNull @Min(1) @JsonDeserialize(using = StrictJson.WholeNumber.class) Integer version,
        @NotNull @JsonDeserialize(using = StrictJson.TrueOrFalse.class) Boolean completed) {

    /** 정의하지 않은 필드가 오면 거절한다(API 명세 1절). */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }
}
