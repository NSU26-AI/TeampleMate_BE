package com.teamplemate.room.dto;

import com.teamplemate.room.entity.Room;
import java.time.Instant;

/** OpenAPI Room. 생성 직후에는 업무·회의·마일스톤이 없다. */
public record RoomResponse(String id, String name, Instant deadlineAt, String timezone,
        String phase, int version, int progressPercent, String nextMeetingId,
        String nextMilestoneId, String complaintBatchTime, boolean isDemo) {
    public static RoomResponse created(Room room) {
        return new RoomResponse(room.getId().toString(), room.name(), room.deadlineAt(), room.timezone(),
                room.phase().name(), room.version(), 0, null, null, "21:00", false);
    }
}
