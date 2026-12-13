/*
 * A064 담당 제안 수락·거절의 요청 본문(openapi OfferResponse). TaskController가 받는다.
 */
package com.teamplemate.task.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;

public record OfferResponseRequest(
        // enum 타입으로 받으면 Jackson이 숫자(순번)도 받아들이므로 문자열로 받아 값을 검사한다
        @NotNull @Pattern(regexp = "ACCEPT|REJECT") String decision,
        String reason) {

    /** 정의하지 않은 필드가 오면 거절한다(API 명세 1절, TaskInput과 같은 방식). */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }

    public boolean accept() {
        return "ACCEPT".equals(decision);
    }
}
