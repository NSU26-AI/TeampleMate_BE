/*
 * complaint 도메인의 RoomSettingsPort 구현. 고충 배치 시각을 rooms.complaint_batch_time에서 읽는다.
 *
 * 누가 부르나: NextCheckScheduler, RuleVoteService.
 * 무엇을 부르나: RoomLookupService. 없는 방이면 RESOURCE_NOT_FOUND가 그대로 올라간다.
 */
package com.teamplemate.room.port;

import com.teamplemate.complaint.port.RoomSettingsPort;
import com.teamplemate.room.service.RoomLookupService;
import java.time.LocalTime;
import org.springframework.stereotype.Component;

@Component
public class RoomSettingsAdapter implements RoomSettingsPort {

    private final RoomLookupService rooms;

    public RoomSettingsAdapter(RoomLookupService rooms) {
        this.rooms = rooms;
    }

    @Override
    public LocalTime complaintBatchTime(long roomId) {
        return rooms.settings(roomId).complaintBatchTime();
    }
}
