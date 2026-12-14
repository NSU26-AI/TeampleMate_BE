/*
 * 임시 어댑터: A의 푸시 구현이 오면 지운다.
 * 아무것도 보내지 않는다. 알림은 메시지를 커밋한 뒤의 부가 작업이라, 503을 내는 다른 임시 어댑터와 달리
 * 조용히 넘어간다(메시지는 앱에서 조회할 수 있다).
 */
package com.teamplemate.conversation.port;

import org.springframework.stereotype.Component;

@Component
public class NoopPushAdapter implements PushPort {

    @Override
    public void notifyTeam(long roomId) {
        // 보내지 않는다
    }

    @Override
    public void notifyMember(long roomId, long memberId) {
        // 보내지 않는다
    }
}
