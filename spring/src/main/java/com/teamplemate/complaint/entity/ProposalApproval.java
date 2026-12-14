/*
 * 제보자에게 받는 게시 동의(ERD proposal_approvals). 정확히 어느 버전·내용에 대한 동의인지 함께 적는다.
 * 상태: PENDING -> APPROVED / REJECTED / EXPIRED. 한 번 끝난 요청은 다시 바뀌지 않는다.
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
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "proposal_approvals")
public class ProposalApproval extends BaseEntity {

    @Column(nullable = false, updatable = false)
    private long proposalId;

    @Column(nullable = false, updatable = false)
    private int proposalVersion;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(nullable = false, length = 64, updatable = false)
    private String contentHash;

    @Column(nullable = false, updatable = false)
    private long reporterMemberId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private ApprovalStatus status;

    @Column(nullable = false, updatable = false)
    private Instant expiresAt;

    private Instant respondedAt;

    /** JPA가 DB에서 읽을 때만 쓴다. */
    protected ProposalApproval() {
    }

    /**
     * 지금 버전의 제안에 대한 동의 요청(PENDING)을 만든다.
     *
     * @param expiresAt 응답 기한(방 시계 기준 요청 후 24시간)
     */
    public static ProposalApproval request(RuleProposal proposal, long reporterMemberId, Instant expiresAt) {
        ProposalApproval approval = new ProposalApproval();
        approval.proposalId = proposal.getId();
        approval.proposalVersion = proposal.getVersion();
        approval.contentHash = proposal.getContentHash();
        approval.reporterMemberId = reporterMemberId;
        approval.status = ApprovalStatus.PENDING;
        approval.expiresAt = expiresAt;
        return approval;
    }

    /**
     * 제보자의 결정을 기록한다. PENDING에서만 된다. 기한이 지났는지는 부르는 서비스가 먼저 확인한다.
     *
     * @param decision APPROVED 또는 REJECTED
     * @param at       응답 시각(방 시계)
     */
    public void respond(ApprovalStatus decision, Instant at) {
        if (decision != ApprovalStatus.APPROVED && decision != ApprovalStatus.REJECTED) {
            throw new IllegalArgumentException("응답은 승인이나 거절이어야 합니다");
        }
        requirePending();
        this.status = decision;
        this.respondedAt = at;
    }

    /** 기한 안에 답이 없어 끝낸다. PENDING에서만 된다. 응답이 아니라서 respondedAt은 비워 둔다. */
    public void expire() {
        requirePending();
        this.status = ApprovalStatus.EXPIRED;
    }

    private void requirePending() {
        if (status != ApprovalStatus.PENDING) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
    }

    public long getProposalId() {
        return proposalId;
    }

    public int getProposalVersion() {
        return proposalVersion;
    }

    public String getContentHash() {
        return contentHash;
    }

    public long getReporterMemberId() {
        return reporterMemberId;
    }

    public ApprovalStatus getStatus() {
        return status;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public Instant getRespondedAt() {
        return respondedAt;
    }
}
