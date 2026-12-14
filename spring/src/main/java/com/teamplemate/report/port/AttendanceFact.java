/*
 * 회의 참석 사실 한 건(A 도메인이 소유한 출석 데이터를 report가 읽는 값 표현).
 * 참석 예정자로 기록된 회의에 대해서만 만들어지며, arrived가 실제 참석 여부다.
 */
package com.teamplemate.report.port;

public record AttendanceFact(long meetingId, long memberId, boolean arrived) {
}
