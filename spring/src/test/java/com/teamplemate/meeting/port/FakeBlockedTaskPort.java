/* 테스트용 BlockedTaskPort. 방별 막힌 업무 제목을 미리 넣는다. #114 어댑터가 붙기 전 확정(A042) 테스트가 쓴다. */
package com.teamplemate.meeting.port;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class FakeBlockedTaskPort implements BlockedTaskPort {

    private final Map<Long, List<String>> titles = new HashMap<>();

    public synchronized void set(long roomId, List<String> blockedTitles) {
        titles.put(roomId, blockedTitles);
    }

    @Override
    public synchronized List<String> blockedTaskTitles(long roomId) {
        return titles.getOrDefault(roomId, List.of());
    }

    public synchronized void clear() {
        titles.clear();
    }
}
