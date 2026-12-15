package com.teamplemate.room.service;

import com.teamplemate.room.dto.RoomPhaseInput;
import com.teamplemate.room.dto.RoomPhaseResponse;
import com.teamplemate.room.repository.RoomRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.CurrentMemberPort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RoomPhaseService {
    private final RoomRepository rooms;
    private final CurrentMemberPort currentMember;

    public RoomPhaseService(RoomRepository rooms, CurrentMemberPort currentMember) {
        this.rooms = rooms;
        this.currentMember = currentMember;
    }

    @Transactional
    public RoomPhaseResponse transition(String rawRoomId, RoomPhaseInput input) {
        long roomId;
        try {
            if (rawRoomId == null || !rawRoomId.matches("[1-9][0-9]{0,18}")) throw new NumberFormatException();
            roomId = Long.parseLong(rawRoomId);
        } catch (NumberFormatException ex) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        if (!currentMember.require(roomId).owner()) throw new ApiException(ErrorCode.FORBIDDEN);
        var room = rooms.lockById(roomId).orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (room.version() != input.version()) throw new ApiException(ErrorCode.VERSION_CONFLICT);
        room.transitionTo(input.phase());
        rooms.flush();
        return RoomPhaseResponse.of(room);
    }
}
