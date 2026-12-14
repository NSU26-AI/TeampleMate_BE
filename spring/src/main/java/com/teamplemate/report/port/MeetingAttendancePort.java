/*
 * 기간 안에 끝난 회의별 참석 사실을 A 도메인에서 읽는 포트. 기여 집계의 회의 참석 근거다.
 */
package com.teamplemate.report.port;

import java.time.Instant;
import java.util.List;

public interface MeetingAttendancePort {

    /**
     * @param from 기간 시작(포함)
     * @param to   기간 끝
     * @return 기간의 완료 회의별 참석 예정자와 도착 여부
     * @throws com.teamplemate.shared.error.ApiException A의 회의 서비스에 닿지 않으면 DEPENDENCY_UNAVAILABLE
     */
    List<AttendanceFact> attendance(long roomId, Instant from, Instant to);
}
