/* openapi AgendaPatch. 안건 전체를 새 목록으로 바꾼다. 항목의 id는 받지만 쓰지 않는다(전체 교체). */
package com.teamplemate.meeting.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.List;

public record AgendaPatch(@Min(1) int version, @NotNull @Valid List<Item> items) {

    /** 정의하지 않은 필드가 오면 거절한다(API 명세 1절). */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }

    public record Item(String id, @NotBlank String text) {

        @JsonAnySetter
        void rejectUnknown(String name, Object value) {
            throw new IllegalArgumentException("정의되지 않은 필드입니다.");
        }
    }
}
