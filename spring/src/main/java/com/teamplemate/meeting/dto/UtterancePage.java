/* openapi UtterancePage. nextCursor는 더 읽을 것이 없으면 null이다. */
package com.teamplemate.meeting.dto;

import java.util.List;

public record UtterancePage(List<UtteranceResponse> items, String nextCursor) {
}
