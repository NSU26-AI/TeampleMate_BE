package com.teamplemate.assignment.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

public record AssignmentConfirm(
        @NotNull @jakarta.validation.constraints.Min(1) Integer version,
        @NotBlank @Size(max = 200) String title,
        @NotBlank @Size(max = 4000) String goal,
        @NotNull OffsetDateTime deadlineAt,
        @NotNull @Size(max = 20) List<@Valid FixedDeadline> intermediateDeadlines,
        @NotNull @Size(max = 50) List<@Valid DeliverableInput> deliverables,
        @NotNull @Size(max = 50) List<@Valid RubricInput> rubricItems) {
    public record FixedDeadline(@NotBlank @Size(max = 200) String title, @NotNull OffsetDateTime dueAt) {
        @JsonAnySetter void rejectUnknown(String name, Object value) { throw new IllegalArgumentException("정의되지 않은 필드입니다."); }
    }
    public record DeliverableInput(@Pattern(regexp = "[1-9][0-9]{0,18}") String id,
            @NotBlank @Size(max = 200) String title, @Size(max = 4000) String description) {
        @JsonAnySetter void rejectUnknown(String name, Object value) { throw new IllegalArgumentException("정의되지 않은 필드입니다."); }
    }
    public record RubricInput(@Pattern(regexp = "[1-9][0-9]{0,18}") String id,
            @NotBlank @Size(max = 200) String title, @DecimalMin("0.00") @Digits(integer = 5, fraction = 2) BigDecimal points,
            @Size(max = 4000) String criteria) {
        @JsonAnySetter void rejectUnknown(String name, Object value) { throw new IllegalArgumentException("정의되지 않은 필드입니다."); }
    }
    @JsonAnySetter
    void rejectUnknown(String name, Object value) { throw new IllegalArgumentException("정의되지 않은 필드입니다."); }
}
