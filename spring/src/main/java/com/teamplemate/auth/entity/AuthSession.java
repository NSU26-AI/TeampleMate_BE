package com.teamplemate.auth.entity;

import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "auth_sessions")
public class AuthSession {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(name = "user_id", nullable = false)
    private long userId;
    @Column(name = "refresh_token_hash", nullable = false, unique = true, length = 64, columnDefinition = "char(64)")
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.CHAR)
    private String refreshTokenHash;
    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;
    @Column(name = "revoked_at")
    private Instant revokedAt;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
    protected AuthSession() {}
    public AuthSession(long userId, String hash, Instant now, Instant expiresAt) {
        this.userId = userId; this.refreshTokenHash = hash; this.createdAt = now;
        this.updatedAt = now; this.expiresAt = expiresAt;
    }
    public long userId() { return userId; }
    public boolean activeAt(Instant now) { return revokedAt == null && expiresAt.isAfter(now); }
    public void revoke(Instant now) { this.revokedAt = now; this.updatedAt = now; }
}
