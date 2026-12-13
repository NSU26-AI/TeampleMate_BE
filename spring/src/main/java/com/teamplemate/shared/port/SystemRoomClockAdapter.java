/*
 * 임시 어댑터: A 구현이 오면 지운다.
 * A의 방 서비스(데모 시간 이동 F-17, timezone 설정)가 아직 없으므로 서버 시각과 Asia/Seoul을 돌려준다.
 * 그래서 A 연동 전 실행 서버에서는 데모 시간 이동이 반영되지 않는다.
 */
package com.teamplemate.shared.port;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import org.springframework.stereotype.Component;

@Component
public class SystemRoomClockAdapter implements RoomClockPort {

    private static final ZoneId DEFAULT_ZONE = ZoneId.of("Asia/Seoul");

    // 이 어댑터 자체가 시간의 출처라서 시스템 시계를 직접 쓴다. 테스트는 FakeRoomClockPort로 시각을 고정한다
    private final Clock clock = Clock.systemUTC();

    @Override
    public Instant roomNow(long roomId) {
        return clock.instant();
    }

    @Override
    public ZoneId roomZone(long roomId) {
        return DEFAULT_ZONE;
    }
}
