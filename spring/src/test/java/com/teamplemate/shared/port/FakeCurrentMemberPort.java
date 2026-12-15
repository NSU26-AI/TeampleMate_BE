/*
 * 테스트용 CurrentMemberPort. 방별로 "지금 요청한 사람"을 미리 넣고, 조회된 roomId를 기록한다.
 * signIn 으로 요청자를 바꾸고, signOut 으로 인증하지 않은 요청을 흉내 낸다.
 * signIn 하지 않은 방은 구성원이 아닌 방이라 FORBIDDEN 을 던진다.
 */
package com.teamplemate.shared.port;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class FakeCurrentMemberPort implements CurrentMemberPort {

    private final Map<Long, CurrentMember> members = new HashMap<>();
    private final List<Long> calls = new ArrayList<>();
    private boolean signedOut;
    // 동시성 테스트용: 스레드마다 다른 요청자를 흉내 낸다. 값이 있으면 전역 값보다 먼저 쓴다
    private final ThreadLocal<Map<Long, CurrentMember>> perThread = ThreadLocal.withInitial(HashMap::new);

    /** 이 방의 요청자를 "지금 스레드에서만" 정한다. 두 사람의 요청을 동시에 보내는 테스트가 쓴다. */
    public void signInOnThisThread(long roomId, long memberId, boolean owner) {
        perThread.get().put(roomId, new CurrentMember(memberId, owner));
    }

    /** 이 스레드에서 정한 요청자를 지운다(스레드 풀 재사용 대비). */
    public void clearThread() {
        perThread.remove();
    }

    /** 이 방의 요청자를 정한다. 다시 부르면 덮어쓰고, signOut 상태도 풀린다. */
    public void signIn(long roomId, long memberId, boolean owner) {
        signedOut = false;
        members.put(roomId, new CurrentMember(memberId, owner));
    }

    /** 이후 모든 조회를 인증 실패(401)로 만든다. */
    public void signOut() {
        signedOut = true;
        members.clear();
    }

    @Override
    public CurrentMember require(long roomId) {
        calls.add(roomId);
        if (signedOut) {
            throw new ApiException(ErrorCode.UNAUTHENTICATED);
        }
        CurrentMember local = perThread.get().get(roomId);
        if (local != null) {
            return local;
        }
        CurrentMember member = members.get(roomId);
        // 값을 넣지 않은 방은 요청자가 구성원이 아닌 방으로 본다(CurrentMemberPort 계약: FORBIDDEN).
        if (member == null) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
        return member;
    }

    public List<Long> calls() {
        return calls;
    }

    /** 넣은 값과 호출 기록을 모두 지운다. 컨텍스트를 함께 쓰는 테스트가 앞 테스트의 영향을 받지 않게 한다. */
    public void clear() {
        members.clear();
        calls.clear();
        signedOut = false;
    }
}
