/*
 * RoomClockPort의 구현. 방의 현재 시각과 timezone을 rooms 값으로 답한다.
 *
 * 누가 부르나: B 도메인의 service(팔로업 하루 1회, 마감 위험도, 승인 대기 24시간 판정, 정기 점검 키 등).
 * 무엇을 부르나: RoomLookupService(방 설정 조회)와 Clock 빈(서버 시각).
 */
package com.teamplemate.room.port;

import com.teamplemate.room.service.RoomLookupService;
import com.teamplemate.shared.port.RoomClockPort;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import org.springframework.stereotype.Component;

@Component
public class RoomClockAdapter implements RoomClockPort {

    private final RoomLookupService rooms;
    private final Clock clock;

    public RoomClockAdapter(RoomLookupService rooms, Clock clock) {
        this.rooms = rooms;
        this.clock = clock;
    }

    /**
     * 데모 방에 옮겨 둔 시각이 있으면 그 값을, 아니면 서버 시각을 돌려준다(A089: 해당 방의 roomNow만 이동).
     * 일반 방은 demo_clock_at에 값이 있어도 무시한다.
     */
    @Override
    public Instant roomNow(long roomId) {
        var settings = rooms.settings(roomId);
        return settings.demo() && settings.demoClockAt() != null ? settings.demoClockAt() : clock.instant();
    }

    @Override
    public ZoneId roomZone(long roomId) {
        return ZoneId.of(rooms.settings(roomId).timezone());
    }
}
