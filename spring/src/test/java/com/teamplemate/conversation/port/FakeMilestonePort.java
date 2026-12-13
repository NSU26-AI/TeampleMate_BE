/* 테스트용 MilestonePort. 방의 마일스톤 마감 날짜를 미리 넣는다. 넣지 않은 마일스톤은 없는 것으로 본다. */
package com.teamplemate.conversation.port;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

public final class FakeMilestonePort implements MilestonePort {

    // 다른 방의 마일스톤이 조회되지 않도록 방 ID까지 키에 넣는다.
    private record Key(long roomId, long milestoneId) {}

    private final Map<Key, LocalDate> dueDates = new HashMap<>();

    public void setDueOn(long roomId, long milestoneId, LocalDate dueOn) {
        dueDates.put(new Key(roomId, milestoneId), dueOn);
    }

    public void clear() {
        dueDates.clear();
    }

    @Override
    public Optional<LocalDate> dueOn(long roomId, long milestoneId) {
        return Optional.ofNullable(dueDates.get(new Key(roomId, milestoneId)));
    }
}
