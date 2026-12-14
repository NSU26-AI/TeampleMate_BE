/*
 * 임시 어댑터: A 구현이 오면 지운다.
 * A의 구성원 서비스가 아직 없으므로 항상 "이름 모름"으로 답한다. 메시지는 이름 없이 나간다.
 */
package com.teamplemate.conversation.port;

import java.util.Optional;
import org.springframework.stereotype.Component;

@Component
public class NoMemberDisplayNameAdapter implements MemberDisplayNamePort {

    @Override
    public Optional<String> find(long roomId, long memberId) {
        return Optional.empty();
    }
}
