package com.teamplemate.room.service;

import com.teamplemate.room.dto.InviteResponse;
import com.teamplemate.room.entity.RoomInvite;
import com.teamplemate.room.repository.RoomInviteRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.idempotency.IdempotencyService;
import com.teamplemate.shared.idempotency.IdempotentResponse;
import com.teamplemate.shared.port.CurrentMemberPort;
import com.teamplemate.shared.security.TokenSecrets;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import org.springframework.stereotype.Service;

@Service
public class RoomInviteService {
    private final RoomInviteRepository invites;
    private final CurrentMemberPort currentMember;
    private final IdempotencyService idempotency;
    private final InviteLinks links;
    private final Clock clock;

    public RoomInviteService(RoomInviteRepository invites, CurrentMemberPort currentMember,
            IdempotencyService idempotency, InviteLinks links, Clock clock) {
        this.invites = invites;
        this.currentMember = currentMember;
        this.idempotency = idempotency;
        this.links = links;
        this.clock = clock;
    }

    public IdempotentResponse<InviteResponse> issue(String value, String key) {
        long roomId = roomId(value);
        long memberId = requireOwner(roomId);
        links.requireConfigured();
        var response = idempotency.execute(idempotency.scope("member:" + memberId, "POST",
                "/api/v1/rooms/" + roomId + "/invites"), key, Map.of(), IssuedInvite.class, () -> {
                    requireOwner(roomId);
                    var now = clock.instant().truncatedTo(ChronoUnit.MICROS);
                    var expiresAt = now.plus(Duration.ofDays(7));
                    String token = links.token(roomId, memberId, key, expiresAt);
                    RoomInvite invite = invites.saveAndFlush(RoomInvite.issue(roomId, TokenSecrets.hash(token), now, expiresAt));
                    return new IdempotentResponse<>(201, new IssuedInvite(invite.getId().toString(),
                            expiresAt.atOffset(ZoneOffset.UTC), links.urlPrefix()));
                });
        IssuedInvite issued = response.body();
        String token = links.token(roomId, memberId, key, issued.expiresAt().toInstant());
        RoomInvite invite = invites.findById(Long.parseLong(issued.id()))
                .orElseThrow(() -> new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE));
        if (!TokenSecrets.equal(invite.tokenHash(), TokenSecrets.hash(token))) {
            throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        return new IdempotentResponse<>(response.status(),
                new InviteResponse(issued.id(), issued.urlPrefix() + token, issued.expiresAt()));
    }

    private long requireOwner(long roomId) {
        var member = currentMember.require(roomId);
        if (!member.owner()) throw new ApiException(ErrorCode.FORBIDDEN);
        return member.memberId();
    }

    private static long roomId(String value) {
        try {
            if (value == null || !value.matches("[1-9][0-9]{0,18}")) throw new NumberFormatException();
            return Long.parseLong(value);
        } catch (NumberFormatException ex) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
    }

    public record IssuedInvite(String id, OffsetDateTime expiresAt, String urlPrefix) { }
}
