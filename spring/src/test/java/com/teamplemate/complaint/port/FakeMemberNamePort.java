/* 테스트용 MemberNamePort. 방별 이름 목록을 미리 넣고, 조회된 roomId를 기록한다. */
package com.teamplemate.complaint.port;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class FakeMemberNamePort implements MemberNamePort {

    private final Map<Long, List<String>> names = new HashMap<>();
    private final List<Long> calls = new ArrayList<>();

    public void setNames(long roomId, List<String> values) {
        names.put(roomId, List.copyOf(values));
    }

    @Override
    public List<String> findAllNames(long roomId) {
        calls.add(roomId);
        return names.getOrDefault(roomId, List.of());
    }

    public List<Long> calls() {
        return calls;
    }
}
