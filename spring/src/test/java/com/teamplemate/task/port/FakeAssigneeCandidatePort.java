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
    // true면 삭제된 UnavailableAssigneeCandidateAdapter(이슈 #109에서 실제 어댑터로 대체됨)처럼 항상 DEPENDENCY_UNAVAILABLE을 던진다
    private boolean unavailable;

    /** A 도메인 어댑터가 아직 없는 운영 구성을 흉내 낸다(항상 503). */
    public void setUnavailable(boolean value) {
        this.unavailable = value;
    }

    public void setProfiles(long roomId, List<AssigneeProfile> values) {
        profiles.put(roomId, List.copyOf(values));
    }

    @Override
    public List<AssigneeProfile> findActiveProfiles(long roomId, Instant until) {
        calls.add(new Call(roomId, until));
        if (unavailable) {
            throw new com.teamplemate.shared.error.ApiException(com.teamplemate.shared.error.ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        // 넣지 않은 방은 후보가 없는 방으로 본다.
        return profiles.getOrDefault(roomId, List.of());
    }

    public List<Call> calls() {
        return calls;
    }

    /** 넣은 값과 호출 기록을 모두 지운다. 컨텍스트를 함께 쓰는 테스트가 앞 테스트의 영향을 받지 않게 한다. */
    public void clear() {
        profiles.clear();
        calls.clear();
        unavailable = false;
    }
}
