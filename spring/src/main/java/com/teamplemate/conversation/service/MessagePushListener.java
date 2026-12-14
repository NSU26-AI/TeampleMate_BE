/*
 * 저장한 메시지의 알림을 PushPort로 요청한다.
 * AFTER_COMMIT: 메시지 트랜잭션이 커밋된 뒤에만 불린다. 롤백된 메시지는 알리지 않는다(API 명세 6절).
 */
package com.teamplemate.conversation.service;

import com.teamplemate.conversation.port.PushPort;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
class MessagePushListener {

    private final PushPort push;

    MessagePushListener(PushPort push) {
        this.push = push;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    void onPosted(MessagePosted event) {
        if (event.notifyMemberId() == null) {
            push.notifyTeam(event.roomId());
        } else {
            push.notifyMember(event.roomId(), event.notifyMemberId());
        }
    }
}
