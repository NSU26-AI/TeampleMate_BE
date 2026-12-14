package com.teamplemate.room.service;

import com.teamplemate.room.dto.InvitePreview;
import com.teamplemate.room.repository.RoomInviteRepository;
import com.teamplemate.room.repository.RoomRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.security.TokenSecrets;
import java.time.Clock;
import java.time.ZoneOffset;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class InvitePreviewService {
    private static final String NOTICE = "방에서의 협업 활동이 기여 기록으로 남습니다.";
    private final RoomInviteRepository invites;
    private final RoomRepository rooms;
    private final Clock clock;

    public InvitePreviewService(RoomInviteRepository invites, RoomRepository rooms, Clock clock) {
        this.invites = invites;
        this.rooms = rooms;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public InvitePreview preview(String token) {
        if (!TokenSecrets.valid(token)) throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        var invite = invites.findByTokenHash(TokenSecrets.hash(token))
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (invite.isExpiredOrRevoked(clock.instant())) throw new ApiException(ErrorCode.INVITE_EXPIRED);
        var room = rooms.findById(invite.roomId()).orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        return new InvitePreview(room.name(), room.deadlineAt().atOffset(ZoneOffset.UTC), NOTICE);
    }
}
