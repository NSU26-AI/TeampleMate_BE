/*
 * A060 세부 단계 제안의 요청 본문(openapi Operation60Request). TaskStepSuggestionController가 받는다.
 * 설명은 모델에 그대로 전달되므로 API 명세의 "텍스트 20,000자" 제한을 둔다(2026-12-15 사용자 결정).
 */
package com.teamplemate.task.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.teamplemate.task.service.TaskCreationService;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * @param title       할 일 제목. 1~200자이고 공백뿐이면 안 된다
 * @param description 할 일 설명. 없어도 되고, 있으면 20,000자까지
 */
public record StepSuggestionRequest(
        @NotBlank @Size(max = TaskCreationService.MAX_TITLE_LENGTH) String title,
        @Size(max = StepSuggestionRequest.MAX_DESCRIPTION_LENGTH) String description) {

    /** 설명의 최대 길이(API 명세의 텍스트 제한). */
    public static final int MAX_DESCRIPTION_LENGTH = 20_000;

    /** 정의하지 않은 필드가 오면 거절한다(API 명세 1절, TaskPatch와 같은 방식). */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }

    // Spring MVC의 DEBUG 로그가 읽은 본문의 toString()을 찍는다. 제목·설명은 로그에 남기지 않는다
    @Override
    public String toString() {
        return "StepSuggestionRequest[]";
    }
}
