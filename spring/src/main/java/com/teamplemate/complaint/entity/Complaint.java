/*
 * 고충 한 건(ERD complaints). 제보자 본인만 볼 수 있는 자원이며 complaint 도메인의 서비스가 만들고 바꾼다.
 * 원문은 여기에 두지 않고 PRIVATE 메시지(sourceMessageId)에만 둔다(CLAUDE.md 7절).
 *
 * 상태 전이는 아래 메서드로만 한다. 표에 없는 전이는 INVALID_STATE다(계획 "상태 전이" 표).
 *   RECEIVED <-> UNVERIFIED / REVIEWING -> (근거가 사라지면 UNVERIFIED) 또는 AWAITING_APPROVAL -> APPROVED / REJECTED / EXPIRED
 *   APPROVED -> PUBLISHED, RECEIVED -> RESOLVED(상담 안내 종결)
 */
package com.teamplemate.complaint.entity;

import com.teamplemate.shared.entity.BaseEntity;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.EnumSet;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "complaints")
public class Complaint extends BaseEntity {

    @Column(nullable = false, updatable = false)
    private long roomId;

    @Column(nullable = false, updatable = false)
    private long reporterMemberId;

    @Column(nullable = false, updatable = false)
    private long sourceMessageId;

    // 분류 전에는 null
    @Enumerated(EnumType.STRING)
    @Column(length = 30)
    private ComplaintCategory category;

    // 에이전트에게 주는 최소 요약
    @Column(columnDefinition = "text")
    private String summary;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private ComplaintStatus status;

    // JSON 문자열을 그대로 jsonb 컬럼에 저장한다
    @JdbcTypeCode(SqlTypes.JSON)
    private String verificationSnapshot;

    private Long ruleProposalId;

    private Instant nextCheckAt;

    /** JPA가 DB에서 읽을 때만 쓴다. */
    protected Complaint() {
    }

    /**
     * 접수한 고충(RECEIVED)을 만든다. 유형은 아직 없다.
     * 원문 메시지가 같은 제보자의 것인지는 부르는 서비스가 확인한다.
     */
    public static Complaint receive(long roomId, long reporterMemberId, long sourceMessageId) {
        Complaint complaint = new Complaint();
        complaint.roomId = roomId;
        complaint.reporterMemberId = reporterMemberId;
        complaint.sourceMessageId = sourceMessageId;
        complaint.status = ComplaintStatus.RECEIVED;
        return complaint;
    }

    /** 유형과 최소 요약을 기록한다. 상태는 그대로다. RECEIVED에서만 된다. */
    public void classify(ComplaintCategory category, String summary) {
        require(ComplaintStatus.RECEIVED);
        this.category = category;
        this.summary = summary;
    }

    /**
     * 근거를 확인하지 못했다. nextCheckAt에 다시 본다. RECEIVED, UNVERIFIED, REVIEWING에서 된다.
     * REVIEWING을 허용하는 이유: 검토에 실패해 초안을 다시 쓰려는데 그사이 근거가 사라질 수 있다.
     */
    public void markUnverified(Instant nextCheckAt) {
        require(ComplaintStatus.RECEIVED, ComplaintStatus.UNVERIFIED, ComplaintStatus.REVIEWING);
        this.status = ComplaintStatus.UNVERIFIED;
        this.nextCheckAt = nextCheckAt;
    }

    /**
     * 근거를 확인하고 초안을 저장해 검토에 들어간다. 재작성한 초안이면 REVIEWING에서 다시 부른다.
     * VERIFIED는 이 순간의 중간 상태라 저장하지 않고 바로 REVIEWING이 된다.
     *
     * @param verificationJson 확인한 기록과 계산 값(JSON). 원문을 넣지 않는다
     */
    public void startReview(long proposalId, String verificationJson) {
        require(ComplaintStatus.RECEIVED, ComplaintStatus.UNVERIFIED, ComplaintStatus.REVIEWING);
        this.status = ComplaintStatus.REVIEWING;
        this.ruleProposalId = proposalId;
        this.verificationSnapshot = verificationJson;
    }

    /** 검토를 통과해 제보자의 동의를 기다린다. */
    public void awaitApproval() {
        move(ComplaintStatus.REVIEWING, ComplaintStatus.AWAITING_APPROVAL);
    }

    /** 제보자가 게시에 동의했다. */
    public void approve() {
        move(ComplaintStatus.AWAITING_APPROVAL, ComplaintStatus.APPROVED);
    }

    /** 제보자가 게시를 거절했다. */
    public void reject() {
        move(ComplaintStatus.AWAITING_APPROVAL, ComplaintStatus.REJECTED);
    }

    /** 24시간 안에 답이 없어 게시하지 않고 끝낸다. */
    public void expire() {
        move(ComplaintStatus.AWAITING_APPROVAL, ComplaintStatus.EXPIRED);
    }

    /** 규칙 투표가 게시됐다. 제보자 승인(APPROVED) 뒤에만 된다. */
    public void publish() {
        move(ComplaintStatus.APPROVED, ComplaintStatus.PUBLISHED);
    }

    /** 규칙 투표의 결과가 적용됐다. 게시(PUBLISHED)한 고충만 끝낼 수 있다(ERD 4절). */
    public void closeAfterVote() {
        move(ComplaintStatus.PUBLISHED, ComplaintStatus.RESOLVED);
    }

    /** 심각한 내용이라 상담 안내로 끝낸다. */
    public void resolve() {
        move(ComplaintStatus.RECEIVED, ComplaintStatus.RESOLVED);
    }

    private void move(ComplaintStatus from, ComplaintStatus to) {
        require(from);
        this.status = to;
    }

    private void require(ComplaintStatus first, ComplaintStatus... rest) {
        if (!EnumSet.of(first, rest).contains(status)) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
    }

    public long getRoomId() {
        return roomId;
    }

    public long getReporterMemberId() {
        return reporterMemberId;
    }

    public long getSourceMessageId() {
        return sourceMessageId;
    }

    public ComplaintCategory getCategory() {
        return category;
    }

    public String getSummary() {
        return summary;
    }

    public ComplaintStatus getStatus() {
        return status;
    }

    public String getVerificationSnapshot() {
        return verificationSnapshot;
    }

    public Long getRuleProposalId() {
        return ruleProposalId;
    }

    public Instant getNextCheckAt() {
        return nextCheckAt;
    }
}
