/*
 * 회의 본체(ERD meetings). 후보 조율부터 정리까지의 한 회의를 나타낸다.
 * 누가 쓰나: meeting 도메인의 service. 동시 수정은 version(낙관적 락)이 막는다.
 */
package com.teamplemate.meeting.entity;

import com.teamplemate.shared.entity.BaseEntity;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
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
     * 회의 시간 투표를 연다(A041). 후보 조율이 끝난 DRAFT에서만 VOTING이 된다.
     * 열린 투표는 회의당 하나라서, 이미 VOTING이면 다시 열 수 없다.
     *
     * @throws ApiException INVALID_STATE: DRAFT가 아닐 때
     */
    public void startVoting() {
        requireStatus(MeetingStatus.DRAFT);
        this.status = MeetingStatus.VOTING;
    }

    /**
     * 이미 VOTING인 회의에서 시간 투표를 다시 연다(앞 투표가 취소되었거나 결과가 적용된 뒤 방장이 확정하기 전).
     * 앞 투표가 채택한 시각은 지운다. 상태는 그대로라 version이 오르도록 수정 시각을 갱신한다.
     *
     * @param at 지금 시각
     * @throws ApiException INVALID_STATE: VOTING이 아닐 때(확정된 회의는 다시 열 수 없다)
     */
    public void restartVoting(Instant at) {
        requireStatus(MeetingStatus.VOTING);
        this.startsAt = null;
        this.endsAt = null;
        markUpdated(at);
    }

    /**
     * 투표에서 채택된 시간을 기록한다. 상태는 VOTING 그대로이고, 방장이 확정(A042)해야 SCHEDULED가 된다.
     *
     * @throws ApiException INVALID_STATE: VOTING이 아닐 때(예: 투표 중에 회의가 취소됨)
     */
    public void adoptSlot(Instant startsAt, Instant endsAt) {
        requireStatus(MeetingStatus.VOTING);
        this.startsAt = startsAt;
        this.endsAt = endsAt;
    }

    /**
     * 채택된 시간으로 회의를 확정한다(A042). 시작·종료는 투표 결과(adoptSlot)로만 정해지므로 여기서 받지 않는다.
     *
     * @param location 장소(없으면 null)
     * @throws ApiException INVALID_STATE: VOTING이 아니거나, 아직 채택된 시간이 없을 때
     */
    public void confirm(String location) {
        requireStatus(MeetingStatus.VOTING);
        if (startsAt == null || endsAt == null) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        this.status = MeetingStatus.SCHEDULED;
        this.location = location;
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

    /**
     * 녹음 정리를 시작한다(A048). 예정(SCHEDULED) 회의만 시작할 수 있고, 처리 중에는 PROCESSING이다.
     * 어떤 녹음으로 정리하는지 recording_file_id에 함께 남긴다(파일은 A 도메인 소유라 ID만 둔다).
     *
     * @throws ApiException INVALID_STATE: SCHEDULED가 아닐 때(취소, 이미 처리 중, 이미 정리 끝)
     */
    public void startProcessing(long recordingFileId) {
        requireStatus(MeetingStatus.SCHEDULED);
        this.status = MeetingStatus.PROCESSING;
        this.recordingFileId = recordingFileId;
    }

    /**
     * 정리가 끝났다. PROCESSING에서만 COMPLETED가 된다.
     *
     * @param at 정리 완료 시각(데모 시간 이동을 따르도록 호출자가 넘긴다)
     * @throws ApiException INVALID_STATE: PROCESSING이 아닐 때
     */
    public void completeProcessing(Instant at) {
        requireStatus(MeetingStatus.PROCESSING);
        this.status = MeetingStatus.COMPLETED;
        this.processedAt = at;
    }

    /**
     * 정리가 실패했다. 다시 시도하거나 회의록을 직접 쓸 수 있도록 SCHEDULED로 되돌린다.
     * 녹음 파일 연결은 그대로 둔다(어떤 녹음에서 실패했는지 남고, 다음 시작이 덮어쓴다).
     *
     * @throws ApiException INVALID_STATE: PROCESSING이 아닐 때
     */
    public void failProcessing() {
        requireStatus(MeetingStatus.PROCESSING);
        this.status = MeetingStatus.SCHEDULED;
    }

    /**
     * 회의록 확정(A051) 때 회의를 정리가 끝난 상태로 맞춘다. 수동 입력(A050) 경로는 녹음 정리(PROCESSING)를 거치지 않아
     * 확정 시점에도 SCHEDULED일 수 있는데, 그대로 두면 출석 어댑터·통계·고충 근거(COMPLETED 회의만 센다)에서 빠진다.
     * SCHEDULED면 COMPLETED로 바꾸고, 이미 COMPLETED(녹음 정리 경로)면 아무것도 하지 않는다.
     *
     * @param at 확정 시각(방 시각, 데모 시간 이동을 따른다)
     * @throws ApiException INVALID_STATE: 취소됐거나 아직 일정 전(DRAFT), 정리 중(PROCESSING)인 회의
     */
    public void completeOnConfirmation(Instant at) {
        if (status == MeetingStatus.COMPLETED) {
            return;
        }
        requireStatus(MeetingStatus.SCHEDULED);
        this.status = MeetingStatus.COMPLETED;
        this.processedAt = at;
    }

    private void requireStatus(MeetingStatus expected) {
        if (status != expected) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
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
