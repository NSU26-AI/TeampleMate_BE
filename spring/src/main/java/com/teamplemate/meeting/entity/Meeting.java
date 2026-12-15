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

    // API의 version 최소값이 1이다(openapi Meeting.version)
    private static final int FIRST_VERSION = 1;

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
        meeting.version = FIRST_VERSION;
        return meeting;
    }

    /** 일정이 이미 정해진 회의(SCHEDULED). 후보 조율(A037) 없이 만드는 최소 경로이며 테스트·시연이 쓴다. */
    public static Meeting scheduled(long roomId, Instant startsAt, Instant endsAt) {
        Meeting meeting = new Meeting();
        meeting.roomId = roomId;
        meeting.status = MeetingStatus.SCHEDULED;
        meeting.startsAt = startsAt;
        meeting.endsAt = endsAt;
        meeting.version = FIRST_VERSION;
        return meeting;
    }

    /**
     * 안건처럼 다른 테이블만 바뀐 경우에도 회의의 version이 올라가게 한다.
     * 그래야 지난 version으로 온 요청을 409로 거절할 수 있다.
     *
     * @param at 지금 시각
     */
    public void touch(Instant at) {
        markUpdated(at);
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
