/*
 * A077 요청 본문(openapi ApprovalResponse). 카드에서 본 버전·해시와 결정을 함께 보낸다.
 */
package com.teamplemate.complaint.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

public record ApprovalDecisionRequest(
        @NotNull @Min(1) Integer proposalVersion,
        @NotBlank String contentHash,
        @NotNull Decision decision) {

    public enum Decision {
        APPROVE, REJECT
    }

    /** 정의하지 않은 필드가 오면 거절한다(API 명세 1절). */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }
}
