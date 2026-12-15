/*
 * 회의의 결정·보류(ERD decisions). 지난 결정과 충돌하면 그 결정을 가리킨다.
 * 누가 쓰나: meeting 도메인의 service. 회의록 확정 때 confirm()으로 확정 표시를 한다.
 */
package com.teamplemate.meeting.entity;

import com.teamplemate.shared.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.util.List;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "decisions")
public class Decision extends BaseEntity {

    @Column(nullable = false, updatable = false)
    private long meetingId;

    @Column(nullable = false, columnDefinition = "text")
    private String text;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private DecisionStatus status;

    /** 충돌하는 이전 결정의 ID. 없으면 null. */
    private Long conflictsWithId;

    /** 근거 발언 ID 목록(jsonb 배열). 같은 회의의 발언인지는 서비스가 검증한다. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false)
    private List<Long> sourceUtteranceIds;

    /** 회의록이 확정되었는가. */
    @Column(nullable = false)
    private boolean confirmed;

    protected Decision() {
    }

    /** 확정 전 결정·보류. */
    public static Decision of(long meetingId, String text, DecisionStatus status, Long conflictsWithId,
            List<Long> sourceUtteranceIds) {
        Decision decision = new Decision();
        decision.meetingId = meetingId;
        decision.text = text;
        decision.status = status;
        decision.conflictsWithId = conflictsWithId;
        decision.sourceUtteranceIds = sourceUtteranceIds;
        return decision;
    }

    /** 회의록 수정(A050)에서 사람이 문구, 상태, 근거 발언을 고친다. 충돌 결정 연결은 그대로 둔다. */
    public void edit(String text, DecisionStatus status, List<Long> sourceUtteranceIds) {
        this.text = text;
        this.status = status;
        this.sourceUtteranceIds = sourceUtteranceIds;
    }

    /** 가리키던 결정이 삭제될 때 충돌 연결을 끊는다(FK 위반 방지). */
    public void clearConflict() {
        this.conflictsWithId = null;
    }

    /** 회의록 확정에 맞춰 확정 표시를 한다. */
    public void confirm() {
        this.confirmed = true;
    }

    public long getMeetingId() {
        return meetingId;
    }

    public String getText() {
        return text;
    }

    public DecisionStatus getStatus() {
        return status;
    }

    public Long getConflictsWithId() {
        return conflictsWithId;
    }

    public List<Long> getSourceUtteranceIds() {
        return sourceUtteranceIds;
    }

    public boolean isConfirmed() {
        return confirmed;
    }
}
