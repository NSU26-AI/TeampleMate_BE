/*
 * 임시 어댑터: A 구현이 오면 지운다.
 * A의 인증과 방 구성원 조회가 아직 없으므로, 누구인지 확인할 수 없는 요청은 모두 401로 거절한다.
 * 아무나 통과시키는 가짜 사용자를 두지 않는다(권한 검사가 빠진 채 서버가 열리는 것을 막는다).
 * 지우지 않고 A의 Adapter를 추가하면 빈이 2개가 되어 서버가 뜨지 않는다.
 */
package com.teamplemate.shared.port;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import org.springframework.stereotype.Component;

// @Component: 서버가 뜰 때 CurrentMemberPort의 구현 빈으로 등록된다
@Component
public class UnavailableCurrentMemberAdapter implements CurrentMemberPort {

    @Override
    public CurrentMember require(long roomId) {
        throw new ApiException(ErrorCode.UNAUTHENTICATED);
    }
}
