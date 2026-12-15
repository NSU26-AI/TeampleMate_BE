/*
 * 투표 본체(ERD votes). 상태 전이는 이 클래스의 메서드로만 한다.
 * 누가 쓰나: vote 도메인의 service.
 */
package com.teamplemate.vote.entity;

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
@Table(name = "votes")
public class Vote extends BaseEntity {

    @Column(nullable = false, updatable = false)
    private long roomId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false, length = 20)
    private VoteKind kind;

    /** 회의 시간 투표(MEETING_TIME)가 가리키는 회의. 다른 종류는 null이다. */
    @Column(updatable = false)
    private Long meetingId;

    @Column(updatable = false)
    private Long taskId;

    @Column(updatable = false)
    private Long ruleProposalId;

    @Column(nullable = false, updatable = false, length = 300)
    private String title;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private VoteStatus status;

    @Column(nullable = false, updatable = false)
    private Instant closesAt;

    private Long winningOptionId;

    @Enumerated(EnumType.STRING)
    @Column(length = 30)
    private VoteResolution resolution;

    @Version
    private int version;

    /** JPA가 DB에서 읽을 때만 쓴다. */
    protected Vote() {
    }

    /** 새로 연 투표(OPEN). 종류에 맞지 않는 연결 ID는 DB 제약이 거절한다. */
    public static Vote open(long roomId, VoteKind kind, Long taskId, Long ruleProposalId, String title,
            Instant closesAt) {
        return open(roomId, kind, null, taskId, ruleProposalId, title, closesAt);
    }

    /** 회의 시간 투표처럼 회의를 가리키는 투표. MEETING_TIME이면 meetingId가 필수다(DB CHECK). */
    public static Vote open(long roomId, VoteKind kind, Long meetingId, Long taskId, Long ruleProposalId,
            String title, Instant closesAt) {
        Vote vote = new Vote();
        vote.meetingId = meetingId;
        vote.roomId = roomId;
        vote.kind = kind;
        vote.taskId = taskId;
        vote.ruleProposalId = ruleProposalId;
        vote.title = title;
        vote.closesAt = closesAt;
        vote.status = VoteStatus.OPEN;
        return vote;
    }

    /** 방 시각 {@code now}에 표를 받을 수 있는가. 마감 시각부터는 닫힌 것으로 본다(API A068). */
    public boolean isAcceptingAt(Instant now) {
        return status == VoteStatus.OPEN && now.isBefore(closesAt);
    }

    /** 마감한다. OPEN에서만 된다. */
    public void close() {
        require(VoteStatus.OPEN);
        this.status = VoteStatus.CLOSED;
    }

    /** 당선 선택지를 정한다. 마감했고 아직 정해지지 않았을 때만 된다. */
    public void decide(long optionId, VoteResolution how) {
        require(VoteStatus.CLOSED);
        if (winningOptionId != null) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        this.winningOptionId = optionId;
        this.resolution = how;
    }

    /** 결과를 적용했다. 결과 효과와 같은 트랜잭션에서 부른다(ERD 4절). */
    public void applied() {
        require(VoteStatus.CLOSED);
        this.status = VoteStatus.APPLIED;
    }

    /** 결과를 적용할 수 없어 끝낸다(할 일 완료, 대상 팀원 퇴장 등). */
    public void cancel() {
        require(VoteStatus.CLOSED);
        this.status = VoteStatus.CANCELLED;
    }

    private void require(VoteStatus expected) {
        if (status != expected) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
    }

    public long getRoomId() {
        return roomId;
    }

    public VoteKind getKind() {
        return kind;
    }

    public Long getMeetingId() {
        return meetingId;
    }

    public Long getTaskId() {
        return taskId;
    }

    public Long getRuleProposalId() {
        return ruleProposalId;
    }

    public String getTitle() {
        return title;
    }

    public VoteStatus getStatus() {
        return status;
    }

    public Instant getClosesAt() {
        return closesAt;
    }

    public Long getWinningOptionId() {
        return winningOptionId;
    }

    public VoteResolution getResolution() {
        return resolution;
    }
}
