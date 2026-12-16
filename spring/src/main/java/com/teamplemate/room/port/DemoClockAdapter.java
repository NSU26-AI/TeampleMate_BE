/*
 * DemoClockPort의 구현. 방의 demo_clock_at을 갱신한다(A089, 이슈 #149).
 *
 * 누가 부르나: DemoAdvanceService(멱등 콜백 안이라 호출자의 트랜잭션에 참여한다), DemoRoomsInitializer(기동 시).
 * 무엇을 부르나: RoomLookupService(방 존재 확인), rooms 테이블(JdbcClient 갱신), DemoProperties(플래그).
 *
 * 플래그(teamplemate.demo.enabled)가 켜져 있으면 is_demo 값과 관계없이 모든 방이 데모 방이다. 시각을 옮기는 순간
 * is_demo도 true로 바꿔, CHECK 제약(is_demo OR demo_clock_at IS NULL)을 지키고 FE가 데모 줄을 보이게 한다.
 * 플래그가 꺼져 있으면 기존대로 is_demo=true인 방만 데모 방이다.
 * WHERE에 id를 항상 건다. 다른 방의 행은 어떤 경우에도 바뀌지 않게 하기 위해서다.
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
    private final DemoProperties properties;

    public DemoClockAdapter(RoomLookupService rooms, JdbcClient jdbc, DemoProperties properties) {
        this.rooms = rooms;
        this.jdbc = jdbc;
        this.properties = properties;
    }

    @Override
    public boolean isDemo(long roomId) {
        // settings가 방이 없으면 RESOURCE_NOT_FOUND를 던지므로 플래그가 켜져 있어도 없는 방은 404다
        boolean demo = rooms.settings(roomId).demo();
        return properties.enabled() || demo;
    }

    @Override
    public void lock(long roomId) {
        // FOR UPDATE: 같은 방의 다른 이동 요청은 이 트랜잭션이 끝날 때까지 여기서 기다린다
        // 플래그가 꺼져 있으면 일반 방은 잠그지 않고 404로 돌려보낸다
        String sql = properties.enabled()
                ? "SELECT id FROM rooms WHERE id = ? FOR UPDATE"
                : "SELECT id FROM rooms WHERE id = ? AND is_demo FOR UPDATE";
        boolean found = jdbc.sql(sql).param(roomId).query(Long.class).optional().isPresent();
        if (!found) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        }
    }

    @Override
    public void moveTo(long roomId, Instant to) {
        // timestamptz는 OffsetDateTime으로 넘겨야 JVM 기본 timezone의 영향을 받지 않는다
        // 플래그가 켜져 있으면 is_demo도 함께 true로 만든다(일반 방이던 기존 방도 옮길 수 있게)
        String sql = properties.enabled()
                ? "UPDATE rooms SET is_demo = true, demo_clock_at = ?, version = version + 1, updated_at = now() WHERE id = ?"
                : "UPDATE rooms SET demo_clock_at = ?, version = version + 1, updated_at = now() WHERE id = ? AND is_demo";
        int updated = jdbc.sql(sql).params(to.atOffset(ZoneOffset.UTC), roomId).update();
        if (updated == 0) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        }
    }

    @Override
    public int markAllDemo() {
        return jdbc.sql("UPDATE rooms SET is_demo = true, version = version + 1, updated_at = now() WHERE NOT is_demo")
                .update();
    }
}
