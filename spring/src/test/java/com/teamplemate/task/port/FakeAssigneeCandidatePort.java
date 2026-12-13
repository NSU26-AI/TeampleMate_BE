/* 테스트용 AssigneeCandidatePort. 방별 후보를 미리 넣고, 호출 인자를 기록한다. */
package com.teamplemate.task.port;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class FakeAssigneeCandidatePort implements AssigneeCandidatePort {

    /** 호출 한 번의 인자. */
    public record Call(long roomId, Instant until) {}

    private final Map<Long, List<AssigneeProfile>> profiles = new HashMap<>();
    private final List<Call> calls = new ArrayList<>();

    public void setProfiles(long roomId, List<AssigneeProfile> values) {
        profiles.put(roomId, List.copyOf(values));
    }

    @Override
    public List<AssigneeProfile> findActiveProfiles(long roomId, Instant until) {
        calls.add(new Call(roomId, until));
        // 넣지 않은 방은 후보가 없는 방으로 본다.
        return profiles.getOrDefault(roomId, List.of());
    }

    public List<Call> calls() {
        return calls;
    }
}
