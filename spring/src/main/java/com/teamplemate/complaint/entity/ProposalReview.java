/*
 * 규칙 제안 한 버전에 대한 검토 결과(ERD proposal_reviews). 검토 에이전트의 응답을 받은 complaint 서비스가 만든다.
 * 한 번 적은 결과는 바꾸지 않는다.
 */
package com.teamplemate.complaint.entity;

import com.teamplemate.shared.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.util.ArrayList;
import java.util.List;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "proposal_reviews")
public class ProposalReview extends BaseEntity {

    @Column(nullable = false, updatable = false)
    private long proposalId;

    @Column(nullable = false, updatable = false)
    private int proposalVersion;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(nullable = false, length = 64, updatable = false)
    private String contentHash;

    // 최초 검토 0, 재작성 뒤 1, 2
    @Column(nullable = false, updatable = false)
    private int attempt;

    @Column(nullable = false, updatable = false)
    private boolean passed;

    // REPORTER_INFERENCE, TARGETING, EVIDENCE_MISMATCH
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, updatable = false)
    private List<String> failureReasons;

    @Column(nullable = false, length = 100, updatable = false)
    private String reviewRunKey;

    /** JPA가 DB에서 읽을 때만 쓴다. */
    protected ProposalReview() {
    }

    /**
     * 지금 버전의 제안에 대한 검토 결과를 만든다. 버전과 해시는 제안에서 읽는다(다른 내용의 통과로 적히지 않게).
     * 제안의 상태는 바꾸지 않으므로 부르는 쪽이 markPassed/markFailed를 함께 부른다.
     */
    public static ProposalReview record(RuleProposal proposal, int attempt, boolean passed,
            List<String> failureReasons, String reviewRunKey) {
        ProposalReview review = new ProposalReview();
        review.proposalId = proposal.getId();
        review.proposalVersion = proposal.getVersion();
        review.contentHash = proposal.getContentHash();
        review.attempt = attempt;
        review.passed = passed;
        review.failureReasons = new ArrayList<>(failureReasons);
        review.reviewRunKey = reviewRunKey;
        return review;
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

    public int getAttempt() {
        return attempt;
    }

    public boolean isPassed() {
        return passed;
    }

    public List<String> getFailureReasons() {
        return List.copyOf(failureReasons);
    }

    public String getReviewRunKey() {
        return reviewRunKey;
    }
}
