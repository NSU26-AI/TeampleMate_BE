/* 할 일 목록 응답(openapi TaskPage). nextCursor가 null이면 마지막 페이지다. */
package com.teamplemate.task.dto;

import java.util.List;

public record TaskPage(List<TaskResponse> items, String nextCursor) {
}
