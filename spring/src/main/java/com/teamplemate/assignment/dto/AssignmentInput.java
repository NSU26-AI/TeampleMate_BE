package com.teamplemate.assignment.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;

public record AssignmentInput(
        @Size(max = 4) List<@NotNull @Pattern(regexp = "[1-9][0-9]{0,18}") String> sourceFileIds,
        @Size(max = 20000) String sourceText) {
    public AssignmentInput {
        if ((sourceFileIds == null || sourceFileIds.isEmpty()) && (sourceText == null || sourceText.isBlank())) {
            throw new IllegalArgumentException("sourceFileIds 또는 sourceText가 필요합니다.");
        }
        if (sourceText != null && sourceText.isBlank()) throw new IllegalArgumentException("sourceText는 비어 있을 수 없습니다.");
    }
    @JsonAnySetter
    void rejectUnknown(String name, Object value) { throw new IllegalArgumentException("정의되지 않은 필드입니다."); }
}
