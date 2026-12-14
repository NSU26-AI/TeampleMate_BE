/*
 * 응답의 팀원별 기여 기록(openapi ReportMember, additionalProperties=false).
 * 발언량, 점수, 순위, AI 평가, 고충 내용, 팀원 간 비교 필드는 PRD F-16에 따라 두지 않는다.
 * ID는 문자열로 직렬화한 BIGINT다.
 */
package com.teamplemate.report.dto;

import java.util.List;

public record ReportMember(String memberId, String nickname, List<String> initialTaskIds,
        List<String> receivedTaskIds, List<String> completedOnTimeTaskIds, List<String> completedLateTaskIds,
        List<String> handedOverTaskIds, int attendedMeetings, int totalMeetings, List<String> evidenceEventIds,
        String explanation, boolean confirmed) {
}
