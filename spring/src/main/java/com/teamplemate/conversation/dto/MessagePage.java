/*
 * 메시지 목록 한 페이지(openapi MessagePage).
 */
package com.teamplemate.conversation.dto;

import java.util.List;

/** @param nextCursor 더 읽을 것이 없으면 null */
public record MessagePage(List<MessageResponse> items, String nextCursor) {
}
