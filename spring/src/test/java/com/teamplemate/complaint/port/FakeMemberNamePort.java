/* 테스트용 MemberNamePort. 방별 이름 목록을 미리 넣고, 조회된 roomId를 기록한다. 목록을 못 읽는 상황도 만든다. */
package com.teamplemate.complaint.port;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class FakeMemberNamePort implements MemberNamePort {

    private final Map<Long, List<String>> names = new HashMap<>();
    private final List<Long> calls = new ArrayList<>();

    private boolean unavailable;

    /** 이후 조회를 503으로 실패시킨다. A의 방 서비스에 닿지 않는 상황이다. */
    public void makeUnavailable() {
        unavailable = true;
    }

    public void setNames(long roomId, List<String> values) {
        names.put(roomId, List.copyOf(values));
    }

    @Override
    public List<String> findAllNames(long roomId) {
        calls.add(roomId);
        if (unavailable) {
            throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        return names.getOrDefault(roomId, List.of());
    }

    public List<Long> calls() {
        return calls;
    }

    /** 넣은 값과 호출 기록을 모두 지운다. 컨텍스트를 함께 쓰는 테스트가 앞 테스트의 영향을 받지 않게 한다. */
    public void clear() {
        names.clear();
        calls.clear();
        unavailable = false;
    }
}
