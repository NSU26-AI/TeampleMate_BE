/* 테스트용 RoomSettingsPort. 넣지 않은 방의 고충 배치 시각은 기본값 21:00이다. */
package com.teamplemate.complaint.port;

import java.time.LocalTime;
import java.util.HashMap;
import java.util.Map;

public final class FakeRoomSettingsPort implements RoomSettingsPort {

    private static final LocalTime DEFAULT = LocalTime.of(21, 0);

    private final Map<Long, LocalTime> batchTimes = new HashMap<>();

    public void setComplaintBatchTime(long roomId, LocalTime time) {
        batchTimes.put(roomId, time);
    }

    @Override
    public LocalTime complaintBatchTime(long roomId) {
        return batchTimes.getOrDefault(roomId, DEFAULT);
    }

    /** 넣은 값을 모두 지운다. */
    public void clear() {
        batchTimes.clear();
    }
}
