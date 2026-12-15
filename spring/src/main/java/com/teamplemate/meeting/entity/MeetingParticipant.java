/*
 * 회의 참석 예정자(ERD meeting_participants). 녹음 동의와 출석 체크 시각을 함께 가진다.
 * 누가 쓰나: meeting 도메인의 service. (meeting_id, member_id)는 DB가 유일하게 지킨다.
 */
package com.teamplemate.meeting.entity;

import com.teamplemate.shared.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.time.Instant;

@Entity
@Table(name = "meeting_participants")
public class MeetingParticipant extends BaseEntity {

    @Column(nullable = false, updatable = false)
    private long meetingId;

    @Column(nullable = false, updatable = false)
    private long memberId;

    private Instant recordingConsentAt;

    private Instant arrivedAt;

    @Column(length = 500)
    private String correctionReason;

    protected MeetingParticipant() {
    }

    public static MeetingParticipant of(long meetingId, long memberId) {
        MeetingParticipant participant = new MeetingParticipant();
        participant.meetingId = meetingId;
        participant.memberId = memberId;
        return participant;
    }

    /** 본인이 녹음에 동의했다. 이미 동의했으면 처음 시각을 지킨다(무시). */
    public void markConsent(Instant at) {
        if (recordingConsentAt == null) {
            this.recordingConsentAt = at;
        }
    }

    /** 본인이 참석을 체크했다. 이미 체크했으면 처음 시각을 지킨다(무시). */
    public void markArrived(Instant at) {
        if (arrivedAt == null) {
            this.arrivedAt = at;
        }
    }

    public long getMeetingId() {
        return meetingId;
    }

    public long getMemberId() {
        return memberId;
    }

    public Instant getRecordingConsentAt() {
        return recordingConsentAt;
    }

    public Instant getArrivedAt() {
        return arrivedAt;
    }

    public String getCorrectionReason() {
        return correctionReason;
    }
}
