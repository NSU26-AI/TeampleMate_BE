/*
 * A071 팀 답장 요청 본문(openapi MessageInput).
 */
package com.teamplemate.conversation.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

/**
 * @param replyToMessageId 답장이 아니면 null. 팔로업 질문에 답하려면 그 질문 메시지의 ID를 넣어야 한다
 */
public record MessageInput(
        @NotBlank String text,
        @Pattern(regexp = "[1-9][0-9]{0,17}") String replyToMessageId) {

    // MVC가 DEBUG 로그에 찍는다. 1:1 대화의 고충 원문일 수 있어 본문을 뺀다(CLAUDE.md 7절)
    @Override
    public String toString() {
        return "MessageInput[replyToMessageId=" + replyToMessageId + "]";
    }

    /** 정의하지 않은 필드가 오면 거절한다(API 명세 1절). 보낸 사람 같은 값을 요청으로 정하지 못하게 한다. */
    @JsonAnySetter
    void rejectUnknown(String name, Object value) {
        throw new IllegalArgumentException("정의되지 않은 필드입니다.");
    }
}
