/*
 * 출석 통계 응답(openapi AttendanceStats). 방 전체 합계만 담고 팀원별 수치는 일부러 없다.
 *
 * 지각 비율의 분모는 observedArrivalCount다. 미체크(unknownCount)는 결석이 아니라 "관측 없음"이므로
 * 분모에 넣지 않고 따로 알려, 에이전트가 모르는 것을 지각 근거로 쓰지 못하게 한다.
 */
package com.teamplemate.meeting.dto;

public record AttendanceStats(
        int meetingCount,
        int observedArrivalCount,
        int unknownCount,
        int lateCount,
        double averageDelayMinutes) {
}
