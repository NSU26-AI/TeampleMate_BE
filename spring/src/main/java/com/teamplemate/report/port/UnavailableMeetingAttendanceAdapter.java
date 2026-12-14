/*
 * 임시 어댑터: A 구현이 오면 지운다.
 * 회의 참석은 A의 회의 서비스에서 와야 한다. 아직 없으므로 503으로 알린다.
 * 빈 목록을 돌려주지 않는 이유: "참석 기록이 없다"로 읽혀 리포트가 조용히 틀린 값을 낸다.
 */
package com.teamplemate.report.port;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class UnavailableMeetingAttendanceAdapter implements MeetingAttendancePort {

    @Override
    public List<AttendanceFact> attendance(long roomId, Instant from, Instant to) {
        throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
    }
}
