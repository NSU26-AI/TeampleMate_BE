/*
 * 회의 본체(ERD meetings). 후보 조율부터 정리까지의 한 회의를 나타낸다.
 * 누가 쓰나: meeting 도메인의 service. 동시 수정은 version(낙관적 락)이 막는다.
 */
package com.teamplemate.meeting.entity;

import com.teamplemate.shared.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;

@Entity
@Table(name = "meetings")
public class Meeting extends BaseEntity {

    @Column(nullable = false, updatable = false)
    private long roomId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private MeetingStatus status;

    /** 확정 시작·종료. 확정 전에는 null이다. */
    private Instant startsAt;

    private Instant endsAt;

    @Column(length = 200)
    private String location;

    /** 녹음 파일(files.id). 파일은 A 도메인 소유라 ID로만 참조한다. */
    private Long recordingFileId;

    /** 회의 정리가 끝난 시각. */
    private Instant processedAt;

    // 낙관적 락: 같은 회의를 두 사람이 동시에 고치면 늦은 쪽이 충돌(409)로 거절된다
    @Version
    private int version;

    /** JPA가 DB에서 읽을 때만 쓴다. */
    protected Meeting() {
    }

    /** 새 회의(DRAFT). 일정은 후보 조율이 끝난 뒤에 정해진다. */
    public static Meeting draft(long roomId) {
        Meeting meeting = new Meeting();
        meeting.roomId = roomId;
        meeting.status = MeetingStatus.DRAFT;
        return meeting;
    }

    public long getRoomId() {
        return roomId;
    }

    public MeetingStatus getStatus() {
        return status;
    }

    public Instant getStartsAt() {
        return startsAt;
    }

    public Instant getEndsAt() {
        return endsAt;
    }

    public String getLocation() {
        return location;
    }

    public Long getRecordingFileId() {
        return recordingFileId;
    }

    public Instant getProcessedAt() {
        return processedAt;
    }

    public int getVersion() {
        return version;
    }
}
