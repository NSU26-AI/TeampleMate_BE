package com.teamplemate.room.service;

import com.teamplemate.room.dto.RoomResponse;
import com.teamplemate.room.port.RoomTaskProgressPort;
import com.teamplemate.room.repository.RoomRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.CurrentMemberPort;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RoomHomeService {
    private final RoomRepository rooms;
    private final CurrentMemberPort currentMember;
    private final RoomTaskProgressPort taskProgress;

    public RoomHomeService(RoomRepository rooms, CurrentMemberPort currentMember, RoomTaskProgressPort taskProgress) {
        this.rooms = rooms;
        this.currentMember = currentMember;
        this.taskProgress = taskProgress;
    }

    @Transactional(readOnly = true)
    public RoomResponse get(String value) {
        long roomId = roomId(value);
        currentMember.require(roomId);
        var room = rooms.findById(roomId).orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        int progress = taskProgress.progressByRoom(List.of(roomId)).getOrDefault(roomId, 0);
        return RoomResponse.overview(room, progress);
    }

    private static long roomId(String value) {
        try {
            if (value == null || !value.matches("[1-9][0-9]{0,18}")) throw new NumberFormatException();
            return Long.parseLong(value);
        } catch (NumberFormatException ex) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
    }
}
