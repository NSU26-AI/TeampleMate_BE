/*
 * 테스트용 MeetingAttendancePort. 방별 참석 사실을 미리 넣고, 호출 인자를 기록한다. 회의 서비스에 못 닿는 상황도 만든다.
 */
package com.teamplemate.report.port;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class FakeMeetingAttendancePort implements MeetingAttendancePort {

    /** 호출 한 번의 인자. */
    public record Call(long roomId, Instant from, Instant to) {}

    private final Map<Long, List<AttendanceFact>> facts = new HashMap<>();
    private final List<Call> calls = new ArrayList<>();
    private boolean unavailable;

    public void setAttendance(long roomId, List<AttendanceFact> attendance) {
        facts.put(roomId, List.copyOf(attendance));
    }

    /** 이후 조회를 503으로 실패시킨다. A의 회의 서비스에 닿지 않는 상황이다. */
    public void makeUnavailable() {
        unavailable = true;
    }

    @Override
    public List<AttendanceFact> attendance(long roomId, Instant from, Instant to) {
        calls.add(new Call(roomId, from, to));
        if (unavailable) {
            throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        return facts.getOrDefault(roomId, List.of());
    }

    public List<Call> calls() {
        return calls;
    }

    /** 넣은 값과 호출 기록을 모두 지운다. */
    public void clear() {
        facts.clear();
        calls.clear();
        unavailable = false;
    }
}
