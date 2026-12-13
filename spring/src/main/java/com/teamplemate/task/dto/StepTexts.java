/*
 * A061 체크리스트 구성 수정의 요청 본문(openapi StepTexts). TaskController가 받아 TaskChecklistService에 넘긴다.
 * steps는 "전체 교체"라서 여기에 없는 기존 단계는 지워지고, 배열 순서가 곧 화면 순서다.
 */
package com.teamplemate.task.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.teamplemate.task.service.TaskCreationService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import tools.jackson.databind.annotation.JsonDeserialize;

public record StepTexts(
        @NotNull @Min(1) @JsonDeserialize(using = StrictJson.WholeNumber.class) Integer version,
        @NotEmpty List<@NotNull @Valid Step> steps) {

    /** 정의하지 않은 필드가 오면 거절한다(API 명세 1절). */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }

    /**
     * @param id   유지하거나 고칠 기존 단계의 ID. 새 단계면 null
     * @param text 단계 문구
     */
    public record Step(
            @Pattern(regexp = "[1-9][0-9]{0,17}") String id,
            @NotNull @Size(min = 1, max = TaskCreationService.MAX_STEP_TEXT_LENGTH) String text) {

        @JsonAnySetter
        void rejectUnknown(String name, Object value) {
            throw new IllegalArgumentException("정의되지 않은 필드입니다.");
        }
    }
}
