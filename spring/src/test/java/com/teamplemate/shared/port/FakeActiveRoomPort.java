/*
 * 테스트용 ActiveRoomPort. 정기 점검(HOURLY) 대상이 되는 활성 방 목록을 미리 넣어 둔다.
 * 넣은 순서를 그대로 돌려주므로, 앞 방의 실패가 뒤 방에 번지지 않는지(방별 예외 격리) 순서로 확인할 수 있다.
 * 기본값은 빈 목록이다(열린 방이 하나도 없는 상태와 같다). 목록 조회 자체가 실패하는 상황도 만든다.
 */
package com.teamplemate.shared.port;

import java.util.List;

public final class FakeActiveRoomPort implements ActiveRoomPort {

    private volatile List<Long> roomIds = List.of();

    /** 활성 방 목록을 정한다. 다시 부르면 덮어쓴다. */
    public void setActiveRoomIds(Long... roomIds) {
        this.roomIds = List.of(roomIds);
    }

    private volatile boolean unavailable;

    /** 이후 조회를 예외로 실패시킨다. DB에 닿지 않는 상황이다. */
    public void makeUnavailable() {
        unavailable = true;
    }

    @Override
    public List<Long> activeRoomIds() {
        if (unavailable) {
            throw new IllegalStateException("활성 방 조회 실패");
        }
        return roomIds;
    }

    /** 목록을 비운다. 컨텍스트를 함께 쓰는 테스트가 앞 테스트의 영향을 받지 않게 한다. */
    public void clear() {
        roomIds = List.of();
        unavailable = false;
    }
}
