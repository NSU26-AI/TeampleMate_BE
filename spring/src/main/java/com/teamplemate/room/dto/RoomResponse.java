package com.teamplemate.room.dto;

import com.teamplemate.room.entity.Room;
import java.time.Instant;

public record RoomResponse(String id, String name, Instant deadlineAt, String timezone,
        String phase, int version, int progressPercent, String nextMeetingId,
        String nextMilestoneId, String complaintBatchTime, boolean isDemo) {
    public static RoomResponse created(Room room) {
        return new RoomResponse(room.getId().toString(), room.name(), room.deadlineAt(), room.timezone(),
                room.phase().name(), room.version(), 0, null, null, "21:00", false);
    }

    public static RoomResponse overview(Room room, int progressPercent) {
        return new RoomResponse(room.getId().toString(), room.name(), room.deadlineAt(), room.timezone(),
                room.phase().name(), room.version(), progressPercent, null, null,
                room.complaintBatchTime().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm")), room.isDemo());
    }

    /** 에이전트 방 상태(A090)용. overview에 다음 회의 ID(없으면 null)를 채운 것이다. */
    public static RoomResponse overview(Room room, int progressPercent, Long nextMeetingId) {
        RoomResponse base = overview(room, progressPercent);
        return new RoomResponse(base.id(), base.name(), base.deadlineAt(), base.timezone(), base.phase(),
                base.version(), base.progressPercent(), nextMeetingId == null ? null : nextMeetingId.toString(),
                base.nextMilestoneId(), base.complaintBatchTime(), base.isDemo());
    }
}
