/*
 * 팔로업 질문 한 건과 그 답장(ERD followups). conversation 도메인의 서비스가 만든다.
 * "같은 방, 같은 사람에게 하루 1회"(PRD)는 DB의 uq_followups가 최종으로 지킨다.
 */
package com.teamplemate.conversation.entity;

import com.teamplemate.shared.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.time.Instant;
import java.time.LocalDate;

@Entity
@Table(name = "followups")
public class Followup extends BaseEntity {

    @Column(nullable = false, updatable = false)
    private long roomId;

    @Column(nullable = false, updatable = false)
    private long memberId;

    // 방 시간대 기준 날짜
    @Column(nullable = false, updatable = false)
    private LocalDate localDate;

    @Column(nullable = false, updatable = false)
    private long taskId;

    @Column(nullable = false, updatable = false)
    private long questionMessageId;

    private Long replyMessageId;

    @Enumerated(EnumType.STRING)
    @Column(length = 20)
    private ReplyClass replyClass;

    private Instant respondedAt;

    /** JPA가 DB에서 읽을 때만 쓴다. */
    protected Followup() {
    }

    /**
     * 질문을 보낸 기록을 만든다. 답장 관련 값은 비어 있다.
     *
     * @param memberId  질문 대상
     * @param localDate 방 시간대의 오늘
     */
    public static Followup ask(long roomId, long memberId, LocalDate localDate, long taskId,
            long questionMessageId) {
        Followup followup = new Followup();
        followup.roomId = roomId;
        followup.memberId = memberId;
        followup.localDate = localDate;
        followup.taskId = taskId;
        followup.questionMessageId = questionMessageId;
        return followup;
    }

    /**
     * 답장을 기록한다. 첫 번째 답장만 남기고 이후 호출은 아무것도 바꾸지 않는다.
     * 추가 답장은 오류가 아니라 평범한 대화이기 때문이다.
     */
    public void recordReply(long replyMessageId, Instant at) {
        if (this.replyMessageId != null) {
            return;
        }
        this.replyMessageId = replyMessageId;
        this.respondedAt = at;
    }

    /** 답장 분류를 적는다. 같은 답장을 다시 분류할 수 있는지는 부르는 서비스가 판단한다. */
    public void classify(ReplyClass c) {
        this.replyClass = c;
    }

    public long getRoomId() {
        return roomId;
    }

    public long getMemberId() {
        return memberId;
    }

    public LocalDate getLocalDate() {
        return localDate;
    }

    public long getTaskId() {
        return taskId;
    }

    public long getQuestionMessageId() {
        return questionMessageId;
    }

    public Long getReplyMessageId() {
        return replyMessageId;
    }

    public ReplyClass getReplyClass() {
        return replyClass;
    }

    public Instant getRespondedAt() {
        return respondedAt;
    }
}
