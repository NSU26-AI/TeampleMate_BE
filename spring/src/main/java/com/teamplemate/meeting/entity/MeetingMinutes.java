/*
 * 회의록(ERD meeting_minutes). 회의 정리 결과와 확정 전 업무 후보를 담는다.
 * 상태 전이는 confirm()으로만 한다. 누가 쓰나: meeting 도메인의 service.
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
import java.util.List;
import java.util.Map;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "meeting_minutes")
public class MeetingMinutes extends BaseEntity {

    private static final int FIRST_VERSION = 1;

    /** 회의마다 하나다(DB UNIQUE). */
    @Column(nullable = false, updatable = false)
    private long meetingId;

    @Column(nullable = false, columnDefinition = "text")
    private String summary;

    /** 확정 전 업무 후보(키, 기존 업무 연결, 자원자, 설명). jsonb 배열로 저장한다. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false)
    private List<Map<String, Object>> taskCandidates;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private MinutesState state;

    // 수정 버전 겸 낙관적 락. 확정과 수정이 겹치면 늦은 쪽이 충돌로 거절된다
    @Version
    private int version;

    private Long confirmedByMemberId;

    private Instant confirmedAt;

    protected MeetingMinutes() {
    }

    /** 정리 결과로 만든 초안. */
    public static MeetingMinutes draft(long meetingId, String summary,
            List<Map<String, Object>> taskCandidates) {
        MeetingMinutes minutes = new MeetingMinutes();
        minutes.meetingId = meetingId;
        minutes.summary = summary;
        minutes.taskCandidates = taskCandidates;
        minutes.state = MinutesState.DRAFT;
        // API의 version 최소값이 1이다(Meeting과 같다). 지정하지 않으면 0으로 시작해 계약을 어긴다
        minutes.version = FIRST_VERSION;
        return minutes;
    }

    /**
     * 회의록을 확정한다. 초안에서만 되고, 이미 확정됐으면 INVALID_STATE(409)다.
     * 시각은 호출자가 넘긴다(데모 시간 이동을 따르기 위해 서버 시계를 직접 읽지 않는다).
     */
    public void confirm(long memberId, Instant at) {
        if (state != MinutesState.DRAFT) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        this.state = MinutesState.CONFIRMED;
        this.confirmedByMemberId = memberId;
        this.confirmedAt = at;
    }

    /**
     * 사람이 회의록을 고친다(A050). 초안에서만 되고, 확정된 뒤에는 INVALID_STATE(409)다.
     * 요약이 그대로여도 "고침" 표시(updatedAt)를 바꿔 version이 반드시 1 오르게 한다.
     * 결정 목록만 바뀐 수정도 회의록 version으로 충돌을 가려야 하기 때문이다.
     *
     * @param at 지금 시각(방 기준, 데모 시간 이동을 따른다)
     */
    public void edit(String summary, Instant at) {
        if (state != MinutesState.DRAFT) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        this.summary = summary;
        markUpdated(at);
    }

    public long getMeetingId() {
        return meetingId;
    }

    public String getSummary() {
        return summary;
    }

    public List<Map<String, Object>> getTaskCandidates() {
        return taskCandidates;
    }

    public MinutesState getState() {
        return state;
    }

    public int getVersion() {
        return version;
    }

    public Long getConfirmedByMemberId() {
        return confirmedByMemberId;
    }

    public Instant getConfirmedAt() {
        return confirmedAt;
    }
}
