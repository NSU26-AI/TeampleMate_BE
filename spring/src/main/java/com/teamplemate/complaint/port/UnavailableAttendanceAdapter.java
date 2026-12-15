/*
 * 임시 어댑터(더 이상 빈이 아니다. meeting/port/AttendanceAdapter가 실제 구현이다. 계약 테스트용으로만 남겨 둔다).
 * 출석은 A의 회의 서비스에서 와야 한다. 아직 없으므로 503으로 알린다.
 * 0을 돌려주지 않는 이유: "지각이 없었다"로 읽혀 고충이 근거 없음으로 처리된다.
 */
package com.teamplemate.complaint.port;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.time.Instant;

public class UnavailableAttendanceAdapter implements AttendancePort {

    @Override
    public int countLate(long roomId, Instant since) {
        throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
    }
}
