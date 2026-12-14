/*
 * A100 save_reply_class 요청 본문(openapi ReplyClassInput + 선택 항목 reasonSummary).
 */
package com.teamplemate.conversation.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.teamplemate.conversation.entity.ReplyClass;
import com.teamplemate.shared.agent.ToolRequest;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * @param replyMessageId    분류할 팔로업 답장 메시지
 * @param connectedMemberId BLOCKED일 때 도움을 요청할 팀원. 다른 분류에는 넣지 않는다
 */
public record ReplyClassRequest(
        @NotNull @Pattern(regexp = ID) String runId,
        @NotNull @Pattern(regexp = ID) String roomId,
        @NotNull @Pattern(regexp = ID) String replyMessageId,
        @NotNull ReplyClass classification,
        @Pattern(regexp = ID) String connectedMemberId,
        @Size(max = 500) String reasonSummary) implements ToolRequest {

    // 문자열 BIGINT ID. 18자리까지면 long 범위를 넘지 않는다
    private static final String ID = "[1-9][0-9]{0,17}";

    /**
     * 연결 대상은 BLOCKED에서만 쓸 수 있다.
     *
     * @throws ApiException 어긋나면 INVALID_FIELD_COMBINATION
     */
    public void requireValidCombination() {
        if (connectedMemberId != null && classification != ReplyClass.BLOCKED) {
            throw new ApiException(ErrorCode.INVALID_FIELD_COMBINATION);
        }
    }

    /** 정의하지 않은 필드가 오면 거절한다(API 명세 1절). */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }
}
