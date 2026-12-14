/*
 * 테스트용 MemberDisplayNamePort. 팀원의 표시 이름은 A 도메인 소유라 방별·팀원별로 미리 넣어 쓴다.
 * 넣지 않은 팀원은 "이름을 모른다"(Optional.empty)로 답한다.
 */
package com.teamplemate.conversation.port;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

public final class FakeMemberDisplayNamePort implements MemberDisplayNamePort {

    private record Key(long roomId, long memberId) {}

    private final Map<Key, String> names = new ConcurrentHashMap<>();

    /** 이 방의 이 팀원 이름을 정한다. */
    public void setName(long roomId, long memberId, String name) {
        names.put(new Key(roomId, memberId), name);
    }

    @Override
    public Optional<String> find(long roomId, long memberId) {
        return Optional.ofNullable(names.get(new Key(roomId, memberId)));
    }

    /** 넣은 값을 모두 지운다. */
    public void clear() {
        names.clear();
    }
}
