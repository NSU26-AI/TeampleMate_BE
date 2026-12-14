/*
 * 테스트용 AttendancePort. 방별 지각 횟수를 미리 넣고, 호출 인자를 기록한다. 출석을 못 읽는 상황도 만든다.
 */
package com.teamplemate.complaint.port;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class FakeAttendancePort implements AttendancePort {

    /** 호출 한 번의 인자. */
    public record Call(long roomId, Instant since) {}

    private final Map<Long, Integer> lates = new HashMap<>();
    private final List<Call> calls = new ArrayList<>();
    private boolean unavailable;

    public void setLate(long roomId, int count) {
        lates.put(roomId, count);
    }

    /** 이후 조회를 503으로 실패시킨다. A의 회의 서비스에 닿지 않는 상황이다. */
    public void makeUnavailable() {
        unavailable = true;
    }

    @Override
    public int countLate(long roomId, Instant since) {
        calls.add(new Call(roomId, since));
        if (unavailable) {
            throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        return lates.getOrDefault(roomId, 0);
    }

    public List<Call> calls() {
        return calls;
    }

    /** 넣은 값과 호출 기록을 모두 지운다. */
    public void clear() {
        lates.clear();
        calls.clear();
        unavailable = false;
    }
}
