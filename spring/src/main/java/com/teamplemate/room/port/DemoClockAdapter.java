/*
 * DemoClockPort의 구현. 데모 방의 demo_clock_at만 갱신한다(A089).
 *
 * 누가 부르나: DemoAdvanceService(멱등 콜백 안이라 호출자의 트랜잭션에 참여한다).
 * 무엇을 부르나: RoomLookupService(데모 여부 조회), rooms 테이블(JdbcClient 갱신).
 *
 * WHERE에 id와 is_demo를 함께 건다. 일반 방이거나 다른 방의 행은 어떤 경우에도 바뀌지 않게 하기 위해서다.
 * version을 올리는 이유: rooms는 JPA @Version 낙관적 락을 쓰므로, 값을 바꾼 사실이 다른 갱신에도 보여야 한다.
 */
package com.teamplemate.room.port;

import com.teamplemate.room.service.RoomLookupService;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.DemoClockPort;
import java.time.Instant;
import java.time.ZoneOffset;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class DemoClockAdapter implements DemoClockPort {

    private final RoomLookupService rooms;
    private final JdbcClient jdbc;

    public DemoClockAdapter(RoomLookupService rooms, JdbcClient jdbc) {
        this.rooms = rooms;
        this.jdbc = jdbc;
    }

    @Override
    public boolean isDemo(long roomId) {
        return rooms.settings(roomId).demo();
    }

    @Override
    public void lock(long roomId) {
        // FOR UPDATE: 같은 방의 다른 이동 요청은 이 트랜잭션이 끝날 때까지 여기서 기다린다
        boolean found = jdbc.sql("SELECT id FROM rooms WHERE id = ? AND is_demo FOR UPDATE")
                .param(roomId).query(Long.class).optional().isPresent();
        if (!found) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        }
    }

    @Override
    public void moveTo(long roomId, Instant to) {
        // timestamptz는 OffsetDateTime으로 넘겨야 JVM 기본 timezone의 영향을 받지 않는다
        int updated = jdbc.sql("""
                UPDATE rooms SET demo_clock_at = ?, version = version + 1, updated_at = now()
                WHERE id = ? AND is_demo
                """).params(to.atOffset(ZoneOffset.UTC), roomId).update();
        if (updated == 0) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        }
    }
}
