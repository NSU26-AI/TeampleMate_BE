/*
 * 임시 어댑터: A가 ActiveRoomPort를 구현하면 이 클래스를 지우고 교체한다.
 * 활성 방을 알 수 없으므로 빈 목록을 돌려준다(정기 점검이 아무 실행도 만들지 않는다).
 * 지우지 않고 A의 구현을 추가하면 빈이 2개가 되어 서버가 뜨지 않는다.
 */
package com.teamplemate.shared.port;

import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class UnavailableActiveRoomAdapter implements ActiveRoomPort {

    @Override
    public List<Long> activeRoomIds() {
        return List.of();
    }
}
