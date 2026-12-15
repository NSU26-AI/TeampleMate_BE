package com.teamplemate.room.port;

import com.teamplemate.room.entity.Room;

/** 회의 생명주기에서 방 단계를 진행할 때 room 도메인에 요청하는 포트. */
public interface RoomPhasePort {
    void advanceTo(long roomId, Room.Phase phase);
}
