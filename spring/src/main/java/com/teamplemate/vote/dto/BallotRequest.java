/* openapi Ballot. A068(투표)과 A069(방장 결정)가 같은 본문을 쓴다. */
package com.teamplemate.vote.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

public record BallotRequest(@NotNull @Pattern(regexp = "[1-9][0-9]{0,17}") String optionId) {

    /** 정의하지 않은 필드가 오면 거절한다(API 명세 1절). */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }
}
