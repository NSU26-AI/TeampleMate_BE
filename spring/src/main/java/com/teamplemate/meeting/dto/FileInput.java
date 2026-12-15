/* openapi FileInput. 정리할 녹음 파일의 ID다. 정의하지 않은 필드는 거절한다(API 명세 1절). */
package com.teamplemate.meeting.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

public record FileInput(@NotNull @Pattern(regexp = "[1-9][0-9]{0,17}") String fileId) {

    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }
}
