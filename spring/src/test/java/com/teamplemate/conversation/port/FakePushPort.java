/* 테스트용 PushPort. 실제로 보내지 않고 누구에게 알리려 했는지만 기록한다. */
package com.teamplemate.conversation.port;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class FakePushPort implements PushPort {

    /** 개인 알림 호출 한 번의 인자. */
    public record MemberCall(long roomId, long memberId) {}

    // 동시 전송 테스트(SendMessageApiTest)에서 여러 스레드가 함께 기록하므로 스레드에 안전한 목록을 쓴다
    private final List<Long> teamCalls = Collections.synchronizedList(new ArrayList<>());
    private final List<MemberCall> memberCalls = Collections.synchronizedList(new ArrayList<>());

    @Override
    public void notifyTeam(long roomId) {
        teamCalls.add(roomId);
    }

    @Override
    public void notifyMember(long roomId, long memberId) {
        memberCalls.add(new MemberCall(roomId, memberId));
    }

    public List<Long> teamCalls() {
        return teamCalls;
    }

    public List<MemberCall> memberCalls() {
        return memberCalls;
    }

    /** 넣은 값과 호출 기록을 모두 지운다. 컨텍스트를 함께 쓰는 테스트가 앞 테스트의 영향을 받지 않게 한다. */
    public void clear() {
        teamCalls.clear();
        memberCalls.clear();
    }
}
