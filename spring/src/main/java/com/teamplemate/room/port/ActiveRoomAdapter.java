/*
 * ActiveRoomPort의 구현. 닫히지 않은 방을 정기 점검 대상으로 알려 준다.
 *
 * 누가 부르나: HourlyRunScheduler(정기 점검, 로그인 사용자 없음).
 * 무엇을 부르나: RoomLookupService.
 */
package com.teamplemate.room.port;

import com.teamplemate.room.service.RoomLookupService;
import com.teamplemate.shared.port.ActiveRoomPort;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class ActiveRoomAdapter implements ActiveRoomPort {

    private final RoomLookupService rooms;

    public ActiveRoomAdapter(RoomLookupService rooms) {
        this.rooms = rooms;
    }

    @Override
    public List<Long> activeRoomIds() {
        return rooms.openRoomIds();
    }
}
