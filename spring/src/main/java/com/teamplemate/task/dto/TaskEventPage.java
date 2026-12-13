/* 업무 변경 근거 목록 응답(openapi TaskEventPage). nextCursor가 null이면 마지막 페이지다. */
package com.teamplemate.task.dto;

import java.util.List;

public record TaskEventPage(List<TaskEventResponse> items, String nextCursor) {
}
