/*
 * 회의 지각 기록을 묻는 포트. 회의와 출석은 A 도메인 소유다.
 *
 * 누가 부르나: ComplaintEvidenceService. "지각" 고충의 근거를 확인할 때.
 * 무엇을 부르나: 인터페이스만 있다. 실제 구현(Adapter)은 A의 회의 서비스가 완성되면 연결한다.
 */
package com.teamplemate.complaint.port;

import java.time.Instant;

/** 출석 조회. */
public interface AttendancePort {

    /**
     * @param roomId 방 ID
     * @param since  이 시각 이후의 회의만 센다
     * @return 방 전체의 지각 횟수. 누가 늦었는지는 돌려주지 않는다
     * @throws com.teamplemate.shared.error.ApiException 기록을 읽지 못하면 DEPENDENCY_UNAVAILABLE.
     *                                                   0을 돌려주면 "근거 없음"으로 읽히므로 안 된다
     */
    int countLate(long roomId, Instant since);
}
