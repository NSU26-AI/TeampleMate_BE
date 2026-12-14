package com.teamplemate.task.port;

import com.teamplemate.room.port.RoomTaskProgressPort;
import com.teamplemate.task.service.RoomTaskProgressService;
import java.util.Collection;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class RoomTaskProgressAdapter implements RoomTaskProgressPort {
    private final RoomTaskProgressService progress;
    public RoomTaskProgressAdapter(RoomTaskProgressService progress) { this.progress = progress; }

    @Override
    public Map<Long, Integer> progressByRoom(Collection<Long> roomIds) {
        return progress.progressByRoom(roomIds);
    }
}
