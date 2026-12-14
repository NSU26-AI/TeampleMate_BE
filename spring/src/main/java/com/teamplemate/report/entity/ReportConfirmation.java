/*
 * 팀원 한 명의 본인 항목 확인과 설명 한 줄(ERD report_confirmations). 한 리포트에 팀원당 한 행(UNIQUE).
 * report 도메인 서비스가 만들고 바꾼다.
 */
package com.teamplemate.report.entity;

import com.teamplemate.shared.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.time.Instant;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "report_confirmations")
public class ReportConfirmation extends BaseEntity {

    // 같은 Aggregate가 아닌 팀원(room_members)은 ID로만 참조한다
    @Column(nullable = false, updatable = false)
    private long reportId;

    @Column(nullable = false, updatable = false)
    private long memberId;

    // 본인 설명. 최대 500자
    @Column(length = 500)
    private String explanation;

    // 확인하지 않았으면 null
    private Instant confirmedAt;

    // 확인한 집계본의 해시. 리포트가 재생성되면 달라져 확인이 무효가 된다
    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(nullable = false, length = 64)
    private String contentHash;

    /** JPA가 DB에서 읽을 때만 쓴다. */
    protected ReportConfirmation() {
    }

    /** 아직 확인하지 않은 행을 만든다. */
    public static ReportConfirmation of(long reportId, long memberId, String contentHash) {
        requireHash(contentHash);
        ReportConfirmation c = new ReportConfirmation();
        c.reportId = reportId;
        c.memberId = memberId;
        c.contentHash = contentHash;
        return c;
    }

    /** 본인 설명을 저장한다. 설명은 확인 대상 집계본(hash)에 대한 것이라 해시도 함께 맞춘다. */
    public void explain(String text, String hash) {
        requireHash(hash);
        if (text != null && text.length() > 500) {
            throw new IllegalArgumentException("설명은 500자 이하여야 한다");
        }
        this.explanation = text;
        this.contentHash = hash;
    }

    /** 확인한다. */
    public void confirm(Instant at) {
        this.confirmedAt = at;
    }

    /** 확인을 취소한다(설명을 고치면 다시 확인받아야 한다). */
    public void cancelConfirmation() {
        this.confirmedAt = null;
    }

    private static void requireHash(String hash) {
        if (hash == null || hash.length() != 64) {
            throw new IllegalArgumentException("contentHash는 64자여야 한다");
        }
    }

    public long getReportId() {
        return reportId;
    }

    public long getMemberId() {
        return memberId;
    }

    public String getExplanation() {
        return explanation;
    }

    public Instant getConfirmedAt() {
        return confirmedAt;
    }

    public String getContentHash() {
        return contentHash;
    }
}
