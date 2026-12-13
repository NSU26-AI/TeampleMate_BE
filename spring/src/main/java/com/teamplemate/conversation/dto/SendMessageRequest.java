/*
 * A099 send_message 요청 본문(openapi ToolMessageInput + 선택 항목 reasonSummary).
 */
package com.teamplemate.conversation.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.teamplemate.shared.agent.ToolRequest;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * @param memberId FOLLOWUP의 질문 대상. SUMMARY에는 넣지 않는다
 * @param taskId   FOLLOWUP이 묻는 할 일. SUMMARY에는 넣지 않는다
 */
public record SendMessageRequest(
        @NotNull @Pattern(regexp = ID) String runId,
        @NotNull @Pattern(regexp = ID) String roomId,
        @Pattern(regexp = ID) String memberId,
        @Pattern(regexp = ID) String taskId,
        @NotNull Kind kind,
        @NotBlank String text,
        @Size(max = 500) String reasonSummary) implements ToolRequest {

    // 문자열 BIGINT ID. 18자리까지면 long 범위를 넘지 않는다
    private static final String ID = "[1-9][0-9]{0,17}";

    /** 도구가 보낼 수 있는 메시지 종류. */
    public enum Kind {
        FOLLOWUP, SUMMARY
    }

    /**
     * kind에 맞는 항목만 있는지 확인한다. FOLLOWUP은 memberId와 taskId가 모두 있어야 하고,
     * SUMMARY는 둘 다 없어야 한다.
     *
     * @throws ApiException 어긋나면 INVALID_FIELD_COMBINATION
     */
    public void requireValidCombination() {
        boolean valid = kind == Kind.FOLLOWUP
                ? memberId != null && taskId != null
                : memberId == null && taskId == null;
        if (!valid) {
            throw new ApiException(ErrorCode.INVALID_FIELD_COMBINATION);
        }
    }

    /** 정의하지 않은 필드가 오면 거절한다(API 명세 1절). */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }
}
