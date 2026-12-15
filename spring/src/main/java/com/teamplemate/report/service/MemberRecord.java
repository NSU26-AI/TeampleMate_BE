/*
 * 팀원 한 명의 기여 기록. 목록은 모두 정렬된 불변 목록이다.
 * 발언량, 점수, 순위, 비교 값은 PRD F-16에 따라 이 타입에 넣지 않는다.
 */
package com.teamplemate.report.service;

import java.util.List;

public record MemberRecord(long memberId, List<Long> initialTaskIds, List<Long> receivedTaskIds,
        List<Long> completedOnTimeTaskIds, List<Long> completedLateTaskIds, List<Long> handedOverTaskIds,
        int attendedMeetings, int totalMeetings, List<Long> evidenceEventIds) {
}
