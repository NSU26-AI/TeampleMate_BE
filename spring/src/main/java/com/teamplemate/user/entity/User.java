package com.teamplemate.user.entity;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.List;

@Entity
@Table(name = "users")
public class User {
    public enum Status { ACTIVE, WITHDRAWN }
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(name = "kakao_subject", nullable = false, unique = true, length = 100)
    private String kakaoSubject;
    @Column(nullable = false, length = 10)
    private String nickname;
    @Column(name = "notification_enabled", nullable = false)
    private boolean notificationEnabled;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20)
    private Status status;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
    @Version
    @Column(nullable = false)
    private int version = 1;
    protected User() {}
    public Long id() { return id; }
    public String nickname() { return nickname; }
    public boolean notificationEnabled() { return notificationEnabled; }
    public boolean active() { return status == Status.ACTIVE; }
    public void updateProfile(String nickname, Boolean notificationEnabled, Instant at) {
        if (nickname != null) this.nickname = nickname;
        if (notificationEnabled != null) this.notificationEnabled = notificationEnabled;
        this.updatedAt = at;
    }
}
