package com.teamplemate.room.dto;

import com.teamplemate.room.entity.Room;

public record RoomPhaseResponse(String id, Room.Phase phase, int version) {
    public static RoomPhaseResponse of(Room room) {
        return new RoomPhaseResponse(room.getId().toString(), room.phase(), room.version());
    }
}
