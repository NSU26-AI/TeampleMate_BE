/*
 * 코드로 집계한 기여 리포트 한 버전(ERD report_snapshots). 집계 내용(snapshot, contentHash)은 만든 뒤 바뀌지 않고
 * 상태만 전이한다. LLM은 쓰지 않는다(PRD). report 도메인 서비스가 만들고 전이시킨다.
 */
package com.teamplemate.report.entity;

import com.teamplemate.shared.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "report_snapshots")
public class ReportSnapshot extends BaseEntity {

    // 다른 Aggregate(방)는 ID로만 참조한다
    @Column(nullable = false, updatable = false)
    private long roomId;

    @Column(nullable = false, updatable = false)
    private int version;

    // 과목명·팀명·기간·집계 근거 ID·멤버별 기록(jsonb)
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, updatable = false)
    private Map<String, Object> snapshot;

    // 확인이 같은 버전을 본 것인지 검증하는 SHA-256(64자)
    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(nullable = false, updatable = false, length = 64)
    private String contentHash;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private ReportStatus status;

    // 전원 확인된 버전의 PDF. files는 A 소유라 ID만 둔다. 지금은 항상 null
    private Long pdfFileId;

    // 확인 대상 팀원 ID 스냅샷
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, updatable = false)
    private List<Long> requiredMemberIds;

    /** JPA가 DB에서 읽을 때만 쓴다. */
    protected ReportSnapshot() {
    }

    /**
     * 새 리포트 버전을 확인 대기 상태로 만든다.
     *
     * @param snapshot          집계 결과(발언량·점수·순위·고충 내용은 넣지 않는다)
     * @param contentHash       집계 내용의 SHA-256(64자)
     * @param requiredMemberIds 확인해야 하는 팀원 ID
     * @param at                만든 시각(데모 시간 이동 F-17을 따르려고 호출자가 넘긴다. 감사 시각은 BaseEntity가 채운다)
     */
    public static ReportSnapshot create(long roomId, int version, Map<String, Object> snapshot,
            String contentHash, List<Long> requiredMemberIds, Instant at) {
        if (contentHash == null || contentHash.length() != 64) {
            throw new IllegalArgumentException("contentHash는 64자여야 한다");
        }
        ReportSnapshot report = new ReportSnapshot();
        report.roomId = roomId;
        report.version = version;
        report.snapshot = new LinkedHashMap<>(snapshot);
        report.contentHash = contentHash;
        report.requiredMemberIds = new ArrayList<>(requiredMemberIds);
        report.status = ReportStatus.AWAITING_CONFIRMATIONS;
        report.markUpdated(at);
        return report;
    }

    /** 전원이 확인했을 때 READY로 바꾼다. 확인 대기 상태에서만 가능하다. */
    public void markReady(Instant at) {
        if (status != ReportStatus.AWAITING_CONFIRMATIONS) {
            throw new IllegalStateException("확인 대기 상태에서만 READY로 바꿀 수 있다: " + status);
        }
        status = ReportStatus.READY;
        markUpdated(at);
    }

    /**
     * READY였던 버전을 확인 대기로 되돌린다(Ruling 10). 전원 확인된 뒤 누가 설명을 고치면 그 사람의 확인이 취소되어
     * "전원 확인" 조건이 깨지기 때문이다. 이미 확인 대기면 그대로 둔다. PDF 생성이 시작된 버전은 되돌릴 수 없다.
     */
    public void reopen(Instant at) {
        if (status == ReportStatus.AWAITING_CONFIRMATIONS) {
            return;
        }
        if (status != ReportStatus.READY) {
            throw new IllegalStateException("READY 상태에서만 확인 대기로 되돌릴 수 있다: " + status);
        }
        status = ReportStatus.AWAITING_CONFIRMATIONS;
        markUpdated(at);
    }

    /** 새 버전이 만들어져 이 버전을 더 쓰지 않는다. 이미 SUPERSEDED면 그대로 둔다. */
    public void supersede(Instant at) {
        if (status == ReportStatus.SUPERSEDED) {
            return;
        }
        status = ReportStatus.SUPERSEDED;
        markUpdated(at);
    }

    public long getRoomId() {
        return roomId;
    }

    public int getVersion() {
        return version;
    }

    public Map<String, Object> getSnapshot() {
        return new LinkedHashMap<>(snapshot);
    }

    public String getContentHash() {
        return contentHash;
    }

    public ReportStatus getStatus() {
        return status;
    }

    public Long getPdfFileId() {
        return pdfFileId;
    }

    public List<Long> getRequiredMemberIds() {
        return List.copyOf(requiredMemberIds);
    }
}
