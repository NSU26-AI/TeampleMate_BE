package com.teamplemate.room.service;

import com.teamplemate.room.dto.RoomPatch;
import com.teamplemate.room.dto.RoomResponse;
import com.teamplemate.room.port.RoomTaskProgressPort;
import com.teamplemate.room.repository.RoomRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.CurrentMemberPort;
import java.time.Clock;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RoomSettingsService {
    private final RoomRepository rooms;
    private final CurrentMemberPort currentMember;
    private final RoomTaskProgressPort progress;
    private final Clock clock;
    public RoomSettingsService(RoomRepository rooms, CurrentMemberPort currentMember,
            RoomTaskProgressPort progress, Clock clock) {
        this.rooms = rooms; this.currentMember = currentMember; this.progress = progress; this.clock = clock;
    }

    @Transactional
    public RoomResponse patch(String rawId, String rawBody) {
        long roomId = id(rawId);
        var input = RoomPatch.parse(rawBody);
        if (!currentMember.require(roomId).owner()) throw new ApiException(ErrorCode.FORBIDDEN);
        var room = rooms.lockById(roomId).orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (room.version() != input.version()) throw new ApiException(ErrorCode.VERSION_CONFLICT);
        if (input.deadlineAt() != null && !input.deadlineAt().isAfter(clock.instant())) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        room.updateSettings(input.name(), input.deadlineAt(), input.complaintBatchTime());
        rooms.flush();
        int percent = progress.progressByRoom(List.of(roomId)).getOrDefault(roomId, 0);
        return RoomResponse.overview(room, percent);
    }
    private static long id(String raw) {
        try {
            if (raw == null || !raw.matches("[1-9][0-9]{0,18}")) throw new NumberFormatException();
            return Long.parseLong(raw);
        } catch (NumberFormatException ex) { throw new ApiException(ErrorCode.VALIDATION_ERROR); }
    }
}
