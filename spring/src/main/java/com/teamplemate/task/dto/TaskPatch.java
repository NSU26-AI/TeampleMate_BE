/*
 * A059 할 일 수정의 요청 본문(openapi TaskPatch). TaskController가 받아 TaskEditService에 넘긴다.
 * version만 필수이고 나머지는 보낸 항목만 바꾼다. 보내지 않았거나 null인 항목은 그대로 둔다.
 */
package com.teamplemate.task.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.teamplemate.task.service.TaskCreationService;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;
import java.util.List;
import tools.jackson.databind.annotation.JsonDeserialize;

public record TaskPatch(
        @NotNull @Min(1) @JsonDeserialize(using = StrictJson.WholeNumber.class) Integer version,
        @Size(min = 1, max = TaskCreationService.MAX_TITLE_LENGTH) String title,
        String description,
        @JsonDeserialize(using = StrictJson.IsoDateTime.class) OffsetDateTime dueAt,
        // 문자열 BIGINT ID. 18자리까지면 long 범위를 넘지 않는다
        List<@NotNull @Pattern(regexp = "[1-9][0-9]{0,17}") String> rubricItemIds,
        List<@NotNull String> requiredSkills,
        @Min(1) @JsonDeserialize(using = StrictJson.WholeNumber.class) Integer estimatedMinutes) {

    /** 정의하지 않은 필드가 오면 거절한다(API 명세 1절, TaskInput과 같은 방식). */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }

    /** version 말고 바꿀 항목이 하나도 없으면 true. */
    public boolean hasNoChange() {
        return title == null && description == null && dueAt == null && rubricItemIds == null
                && requiredSkills == null && estimatedMinutes == null;
    }
}
