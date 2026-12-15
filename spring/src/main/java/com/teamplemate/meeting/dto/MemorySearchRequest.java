/*
 * 회의 기억 검색 도구 요청 본문(openapi Operation96Request). A096 search_memory가 받는다.
 */
package com.teamplemate.meeting.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.teamplemate.shared.agent.ToolRequest;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * runId가 그 방의 살아 있는 실행인지는 ToolCallAspect가 확인한다. reasonSummary는 선택 항목이다.
 * limit은 1~10이고 없으면 5건이다. query는 공백뿐인 문자열도 거절한다(openapi는 1자 이상만 정하지만 의미 없는 질의다).
 */
public record MemorySearchRequest(
        @NotNull @Pattern(regexp = ID) String runId,
        @NotNull @Pattern(regexp = ID) String roomId,
        @NotBlank String query,
        @Min(1) @Max(10) Integer limit,
        @Size(max = 500) String reasonSummary) implements ToolRequest {

    // 문자열 BIGINT ID. 18자리까지면 long 범위를 넘지 않는다
    private static final String ID = "[1-9][0-9]{0,17}";

    /** limit을 보내지 않았을 때의 건수. 문서에 없어 새로 정했다. */
    public static final int DEFAULT_LIMIT = 5;

    /** 정의하지 않은 필드가 오면 거절한다(API 명세 1절). */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }

    /** limit이 없으면 기본값을 돌려준다. */
    public int effectiveLimit() {
        return limit == null ? DEFAULT_LIMIT : limit;
    }
}
