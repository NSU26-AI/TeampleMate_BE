/*
 * openapi MinutesPatch. 회의록 요약과 결정 목록을 새 값으로 바꾼다(A050).
 * decisions는 전체 교체다: id가 있으면 그 결정을 수정하고, 없으면 추가하며, 빠진 기존 결정은 삭제한다.
 */
package com.teamplemate.meeting.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.teamplemate.meeting.entity.DecisionStatus;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.util.List;

public record MinutesPatch(@Min(1) int version, @NotNull String summary,
        @NotNull List<@NotNull @Valid Decision> decisions) {

    /** 정의하지 않은 필드가 오면 거절한다(API 명세 1절). */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }

    /** id는 기존 결정을 고칠 때만 보낸다. status는 enum이라 DECIDED·DEFERRED 외에는 읽을 때 거절된다. */
    public record Decision(@Pattern(regexp = "[1-9][0-9]{0,17}") String id, @NotBlank String text,
            @NotNull DecisionStatus status,
            @NotNull List<@NotNull @Pattern(regexp = "[1-9][0-9]{0,17}") String> sourceUtteranceIds) {

        @JsonAnySetter
        void rejectUnknown(String name, Object value) {
            throw new IllegalArgumentException("정의되지 않은 필드입니다.");
        }
    }
}
