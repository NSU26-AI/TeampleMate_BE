/*
 * 제보자에게 받는 게시 동의(ERD proposal_approvals). 정확히 어느 버전·내용에 대한 동의인지 함께 적는다.
 * 지금은 요청(PENDING)을 만드는 것까지다. 응답·만료 전이는 승인 응답 작업에서 추가한다.
 */
package com.teamplemate.complaint.entity;

import com.teamplemate.shared.entity.BaseEntity;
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
