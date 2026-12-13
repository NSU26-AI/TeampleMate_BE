/*
 * A057 할 일 직접 추가의 요청 본문(openapi TaskInput). TaskController가 받아 NewTaskCommand로 바꾼다.
 * 여기의 검증 애노테이션은 어느 항목이 틀렸는지(fieldErrors) 알려 주기 위한 것이고,
 * 같은 규칙을 NewTaskCommand도 확인한다(회의록 경로는 이 DTO를 거치지 않는다).
 */
package com.teamplemate.task.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.teamplemate.task.service.TaskCreationService;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;
import java.util.List;
import tools.jackson.databind.annotation.JsonDeserialize;

public record TaskInput(
        @NotNull @Size(min = 1, max = TaskCreationService.MAX_TITLE_LENGTH) String title,
        String description,
        // offset이 없는 문자열이나 숫자는 JSON을 읽는 단계에서 400이 된다
        @NotNull @JsonDeserialize(using = StrictJson.IsoDateTime.class) OffsetDateTime dueAt,
        @Pattern(regexp = ID) String milestoneId,
        List<@NotNull @Pattern(regexp = ID) String> rubricItemIds,
        @NotNull List<@NotNull String> requiredSkills,
        @NotNull @Min(1) @JsonDeserialize(using = StrictJson.WholeNumber.class) Integer estimatedMinutes,
        @NotEmpty List<@NotNull @Size(min = 1, max = TaskCreationService.MAX_STEP_TEXT_LENGTH) String> stepTexts,
        @Pattern(regexp = ID) String proposeToMemberId) {

    // 문자열 BIGINT ID. 18자리까지면 long 범위를 넘지 않는다
    private static final String ID = "[1-9][0-9]{0,17}";

    /**
     * 정의하지 않은 필드가 오면 거절한다(API 명세 1절). Jackson은 record에 없는 이름을 만나면 이 메서드를 부르고,
     * 여기서 던진 예외는 "읽을 수 없는 본문"(400)이 된다. 전역 설정을 바꾸지 않아 A의 DTO에는 영향이 없다.
     */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }

    /** 검증을 통과한 본문을 유스케이스 입력으로 바꾼다. */
    public TaskCreationService.NewTaskCommand toCommand() {
        return new TaskCreationService.NewTaskCommand(title, description, dueAt.toInstant(), id(milestoneId),
                requiredSkills, estimatedMinutes, stepTexts,
                rubricItemIds == null ? List.of() : rubricItemIds.stream().map(Long::valueOf).toList(),
                id(proposeToMemberId));
    }

    private static Long id(String value) {
        return value == null ? null : Long.valueOf(value);
    }
}
