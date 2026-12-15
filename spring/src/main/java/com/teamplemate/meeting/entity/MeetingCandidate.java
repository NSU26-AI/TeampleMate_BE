package com.teamplemate.meeting.entity;

import com.teamplemate.shared.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.time.Instant;

@Entity
@Table(name = "meeting_candidates")
public class MeetingCandidate extends BaseEntity {
    public enum Relaxation { NONE, LATE_JOIN, SHORTEN }

    @Column(nullable = false, updatable = false) private long meetingId;
    @Column(nullable = false, updatable = false) private Instant startsAt;
    @Column(nullable = false, updatable = false) private Instant endsAt;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false, length = 20) private Relaxation relaxation;
    @Column(updatable = false) private Long lateMemberId;
    @Column(updatable = false) private Instant lateJoinAt;
    @Column(nullable = false, updatable = false, length = 30) private String calculationVersion;
    @Column(nullable = false, updatable = false) private Instant expiresAt;

    protected MeetingCandidate() { }

    public static MeetingCandidate of(long meetingId, Instant startsAt, Instant endsAt, Relaxation relaxation,
            Long lateMemberId, Instant lateJoinAt, String calculationVersion, Instant expiresAt) {
        var candidate = new MeetingCandidate();
        candidate.meetingId = meetingId;
        candidate.startsAt = startsAt;
        candidate.endsAt = endsAt;
        candidate.relaxation = relaxation;
        candidate.lateMemberId = lateMemberId;
        candidate.lateJoinAt = lateJoinAt;
        candidate.calculationVersion = calculationVersion;
        candidate.expiresAt = expiresAt;
        return candidate;
    }

    public long getMeetingId() { return meetingId; }
    public Instant getStartsAt() { return startsAt; }
    public Instant getEndsAt() { return endsAt; }
    public Relaxation getRelaxation() { return relaxation; }
    public Long getLateMemberId() { return lateMemberId; }
    public Instant getLateJoinAt() { return lateJoinAt; }
    public String getCalculationVersion() { return calculationVersion; }
    public Instant getExpiresAt() { return expiresAt; }
}
