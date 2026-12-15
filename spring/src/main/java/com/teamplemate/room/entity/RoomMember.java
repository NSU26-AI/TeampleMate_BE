package com.teamplemate.room.entity;

import com.teamplemate.shared.entity.BaseEntity;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "room_members")
public class RoomMember extends BaseEntity {
    public enum Role { OWNER, MEMBER }
    public enum Status { ACTIVE, LEFT }

    @Column(name = "room_id", nullable = false) private long roomId;
    @Column(name = "user_id", nullable = false) private long userId;
    @Column(nullable = false, length = 10) private String nickname;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private Role role;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private Status status;
    @Column(name = "schedule_consent_at", nullable = false) private Instant scheduleConsentAt;
    @Column(name = "contribution_notice_at", nullable = false) private Instant contributionNoticeAt;
    @Column(name = "joined_at", nullable = false) private Instant joinedAt;

    protected RoomMember() { }

    public boolean isOwner() { return role == Role.OWNER; }
    public long userId() { return userId; }
    public String nickname() { return nickname; }
    public Role role() { return role; }
    public Status status() { return status; }

    public void rename(String nickname) {
        validateNickname(nickname);
        this.nickname = nickname;
    }

    public static void validateNickname(String nickname) {
        if (nickname == null || nickname.isBlank() || nickname.codePointCount(0, nickname.length()) < 2
                || nickname.codePointCount(0, nickname.length()) > 10
                || nickname.codePoints().anyMatch(Character::isISOControl)) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
    }

    public static RoomMember owner(long roomId, long userId, String nickname, Instant consentedAt) {
        var member = member(roomId, userId, nickname, consentedAt);
        member.role = Role.OWNER;
        return member;
    }

    public static RoomMember member(long roomId, long userId, String nickname, Instant consentedAt) {
        RoomMember member = new RoomMember();
        member.roomId = roomId;
        member.userId = userId;
        member.rename(nickname);
        member.role = Role.MEMBER;
        member.status = Status.ACTIVE;
        member.scheduleConsentAt = consentedAt;
        member.contributionNoticeAt = consentedAt;
        member.joinedAt = consentedAt;
        return member;
    }

    public void rejoin(String nickname, Instant consentedAt) {
        if (status != Status.LEFT) throw new IllegalStateException("퇴장 멤버만 다시 입장할 수 있습니다.");
        rename(nickname);
        role = Role.MEMBER;
        status = Status.ACTIVE;
        scheduleConsentAt = consentedAt;
        contributionNoticeAt = consentedAt;
    }
}
