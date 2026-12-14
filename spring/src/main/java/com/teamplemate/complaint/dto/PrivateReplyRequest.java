/*
 * A105 send_private_message 요청 본문(openapi PrivateReplyInput + 선택 항목 reasonSummary).
 * 수신자 항목이 없는 것이 핵심이다. 수신자는 실행의 주인으로 서버가 정한다.
 */
package com.teamplemate.complaint.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.teamplemate.shared.agent.ToolRequest;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

public record PrivateReplyRequest(
        @NotNull @Pattern(regexp = ID) String roomId,
        @NotNull @Pattern(regexp = ID) String runId,
        @NotBlank String text,
        @Size(max = 500) String reasonSummary) implements ToolRequest {

    // 문자열 BIGINT ID. 18자리까지면 long 범위를 넘지 않는다
    private static final String ID = "[1-9][0-9]{0,17}";

    // MVC가 DEBUG 로그에 찍는다. 답장에는 고충 내용이 섞일 수 있어 본문과 이유를 뺀다(CLAUDE.md 7절)
    @Override
    public String toString() {
        return "PrivateReplyRequest[roomId=" + roomId + ", runId=" + runId + "]";
    }

    /** 정의하지 않은 필드(memberId 등)가 오면 거절한다(API 명세 1절). */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }
}
