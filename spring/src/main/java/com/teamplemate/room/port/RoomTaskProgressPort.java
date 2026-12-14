package com.teamplemate.room.port;

import java.util.Collection;
import java.util.Map;

public interface RoomTaskProgressPort {
    Map<Long, Integer> progressByRoom(Collection<Long> roomIds);
}
