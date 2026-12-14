package com.teamplemate.room.entity;

import jakarta.persistence.*;
import java.time.Instant;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "room_invites")
public class RoomInvite {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY) private Long id;
    @Column(name = "room_id", nullable = false) private long roomId;
    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "token_hash", nullable = false, length = 64) private String tokenHash;
    @Column(name = "expires_at", nullable = false) private Instant expiresAt;
    @Column(name = "revoked_at") private Instant revokedAt;
    @Column(name = "created_at", nullable = false, updatable = false) private Instant createdAt;
    @Column(name = "updated_at", nullable = false) private Instant updatedAt;

    protected RoomInvite() { }

    public static RoomInvite issue(long roomId, String tokenHash, Instant now, Instant expiresAt) {
        RoomInvite invite = new RoomInvite();
        invite.roomId = roomId;
        invite.tokenHash = tokenHash;
        invite.expiresAt = expiresAt;
        invite.createdAt = now;
        invite.updatedAt = now;
        return invite;
    }

    public Long getId() { return id; }
    public String tokenHash() { return tokenHash; }
    public long roomId() { return roomId; }
    public boolean isExpiredOrRevoked(Instant now) {
        return revokedAt != null || !expiresAt.isAfter(now);
    }

    public void revoke(Instant now) {
        if (revokedAt == null) {
            revokedAt = now;
            updatedAt = now;
        }
    }
}
