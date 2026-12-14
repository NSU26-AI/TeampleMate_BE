package com.teamplemate.room.service;

import com.teamplemate.room.repository.RoomInviteRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.CurrentMemberPort;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RoomInviteRevocationService {
    private final RoomInviteRepository invites;
    private final CurrentMemberPort currentMember;
    private final Clock clock;

    public RoomInviteRevocationService(RoomInviteRepository invites, CurrentMemberPort currentMember, Clock clock) {
        this.invites = invites;
        this.currentMember = currentMember;
        this.clock = clock;
    }

    @Transactional
    public void revoke(String rawRoomId, String rawInviteId) {
        long roomId = id(rawRoomId);
        long inviteId = id(rawInviteId);
        if (!currentMember.require(roomId).owner()) throw new ApiException(ErrorCode.FORBIDDEN);
        var invite = invites.findByRoomIdAndId(roomId, inviteId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        invite.revoke(clock.instant().truncatedTo(ChronoUnit.MICROS));
    }

    private static long id(String value) {
        try {
            if (value == null || !value.matches("[1-9][0-9]{0,18}")) throw new NumberFormatException();
            return Long.parseLong(value);
        } catch (NumberFormatException ex) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
    }
}
