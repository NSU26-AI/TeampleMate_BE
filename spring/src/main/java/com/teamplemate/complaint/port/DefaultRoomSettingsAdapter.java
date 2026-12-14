/*
 * 임시 어댑터: A 구현이 오면 지운다.
 * 방 설정이 아직 없어 모든 방의 고충 배치 시각을 기본값 21:00으로 답한다.
 * 출석·이름과 달리 503이 아닌 이유: 기본값을 써도 잘못된 판정이나 노출이 생기지 않는다.
 */
package com.teamplemate.complaint.port;

import java.time.LocalTime;
import org.springframework.stereotype.Component;

@Component
public class DefaultRoomSettingsAdapter implements RoomSettingsPort {

    private static final LocalTime DEFAULT_BATCH_TIME = LocalTime.of(21, 0);

    @Override
    public LocalTime complaintBatchTime(long roomId) {
        return DEFAULT_BATCH_TIME;
    }
}
