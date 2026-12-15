package com.teamplemate.room.service;

import com.teamplemate.room.dto.RoomPhaseInput;
import com.teamplemate.room.dto.RoomPhaseResponse;
import com.teamplemate.room.repository.RoomRepository;
import com.teamplemate.room.entity.Room;
import com.teamplemate.room.port.RoomPhasePort;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.CurrentMemberPort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RoomPhaseService implements RoomPhasePort {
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

    /** 내부 도메인 이벤트에 따른 단계 전환. 이미 목표 단계 이상이면 재시도에 안전하게 아무것도 하지 않는다. */
    @Override
    @Transactional
    public void advanceTo(long roomId, Room.Phase target) {
        var room = rooms.lockById(roomId).orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (target == null || room.phase() == Room.Phase.CLOSED || room.phase().ordinal() >= target.ordinal()) return;
        while (room.phase().ordinal() < target.ordinal()) {
            room.transitionTo(Room.Phase.values()[room.phase().ordinal() + 1]);
        }
        rooms.flush();
    }
}
