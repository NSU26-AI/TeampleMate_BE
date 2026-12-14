/*
 * 임시 어댑터: A 구현이 오면 지운다.
 * 출석은 A의 회의 서비스에서 와야 한다. 아직 없으므로 503으로 알린다.
 * 0을 돌려주지 않는 이유: "지각이 없었다"로 읽혀 고충이 근거 없음으로 처리된다.
 */
package com.teamplemate.complaint.port;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.time.Instant;
import org.springframework.stereotype.Component;

@Component
public class UnavailableAttendanceAdapter implements AttendancePort {

    @Override
    public int countLate(long roomId, Instant since) {
        throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
    }
}
