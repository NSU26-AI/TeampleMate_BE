/* 테스트용 RoomClockPort. 방별 시각과 timezone을 미리 넣고, 조회된 roomId를 기록한다. */
package com.teamplemate.shared.port;

import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class FakeRoomClockPort implements RoomClockPort {

    private final Map<Long, Instant> nows = new HashMap<>();
    private final Map<Long, java.time.Duration> steps = new HashMap<>();
    private final Map<Long, ZoneId> zones = new HashMap<>();
    // 동시 호출 테스트(ToolBudgetTest)에서 여러 스레드가 함께 기록하므로 스레드에 안전한 목록을 쓴다
    private final List<Long> nowCalls = Collections.synchronizedList(new ArrayList<>());
    private final List<Long> zoneCalls = Collections.synchronizedList(new ArrayList<>());

    public synchronized void setRoomNow(long roomId, Instant now) {
        nows.put(roomId, now);
        steps.remove(roomId);
    }

    /** 동시성 테스트용. roomNow를 부를 때마다 시각이 step씩 늘어, 스레드마다 다른 시각을 받게 한다. */
    public synchronized void setRoomNowStep(long roomId, Instant first, java.time.Duration step) {
        nows.put(roomId, first);
        steps.put(roomId, step);
    }

    public void setRoomZone(long roomId, ZoneId zone) {
        zones.put(roomId, zone);
    }

    @Override
    public synchronized Instant roomNow(long roomId) {
        nowCalls.add(roomId);
        Instant now = required(nows, roomId);
        java.time.Duration step = steps.get(roomId);
        if (step != null) {
            nows.put(roomId, now.plus(step));
        }
        return now;
    }

    @Override
    public ZoneId roomZone(long roomId) {
        zoneCalls.add(roomId);
        return required(zones, roomId);
    }

    public List<Long> nowCalls() {
        return nowCalls;
    }

    public List<Long> zoneCalls() {
        return zoneCalls;
    }

    // 값을 넣지 않은 방을 조회하면 null 로 조용히 넘어가지 않고 테스트 준비 실수를 바로 알린다.
    private static <T> T required(Map<Long, T> values, long roomId) {
        T value = values.get(roomId);
        if (value == null) {
            throw new IllegalStateException("Fake에 값을 넣지 않은 방입니다: " + roomId);
        }
        return value;
    }

    /** 넣은 값과 호출 기록을 모두 지운다. 컨텍스트를 함께 쓰는 테스트가 앞 테스트의 영향을 받지 않게 한다. */
    public void clear() {
        nows.clear();
        steps.clear();
        zones.clear();
        nowCalls.clear();
        zoneCalls.clear();
    }
}
