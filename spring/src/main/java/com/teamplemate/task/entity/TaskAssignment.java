/*
 * 담당 제안 한 건(ERD task_assignments). 제안·수락·거절·이관 이력이 행으로 쌓인다.
 * task 도메인의 배분 서비스가 만들고 응답을 반영한다.
 * "업무당 열린 제안 1개, 수락 1개"는 DB의 부분 유니크 인덱스가 함께 지킨다.
 */
package com.teamplemate.task.entity;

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
@Table(name = "task_assignments")
public class TaskAssignment extends BaseEntity {

    @Column(nullable = false, updatable = false)
    private long taskId;

    @Column(nullable = false, updatable = false)
    private long memberId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private AssignmentStatus status;

    // 제안 이유 문장
    @Column(nullable = false, columnDefinition = "text", updatable = false)
    private String reason;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, updatable = false)
    private ScoreSnapshot scoreSnapshot;

    @Column(nullable = false, updatable = false)
    private boolean volunteered;

    @Column(nullable = false, updatable = false)
    private Instant proposedAt;

    private Instant respondedAt;

    private Instant endedAt;

    // 거절 사유. 거절하지 않았거나 사유를 적지 않으면 null
    @Column(columnDefinition = "text")
    private String responseReason;

    /** JPA가 DB에서 읽을 때만 쓴다. */
    protected TaskAssignment() {
    }

    /**
     * 새 담당 제안(PROPOSED)을 만든다.
     *
     * @param reason        후보에게 보여 줄 제안 이유
     * @param scoreSnapshot 코드가 계산한 점수와 근거
     * @param volunteered   회의에서 자원한 후보인지
     * @param at            제안 시각
     */
    public static TaskAssignment propose(long taskId, long memberId, String reason,
            ScoreSnapshot scoreSnapshot, boolean volunteered, Instant at) {
        TaskAssignment assignment = new TaskAssignment();
        assignment.taskId = taskId;
        assignment.memberId = memberId;
        assignment.status = AssignmentStatus.PROPOSED;
        assignment.reason = reason;
        assignment.scoreSnapshot = scoreSnapshot;
        assignment.volunteered = volunteered;
        assignment.proposedAt = at;
        return assignment;
    }

    /**
     * 후보가 수락한다(PROPOSED → ACCEPTED).
     *
     * @throws ApiException 열린 제안이 아니면 INVALID_STATE
     */
    public void accept(Instant at) {
        requireStatus(AssignmentStatus.PROPOSED);
        this.status = AssignmentStatus.ACCEPTED;
        this.respondedAt = at;
    }

    /**
     * 후보가 거절한다(PROPOSED → REJECTED).
     *
     * @param rejectReason 거절 사유. 없으면 null
     * @throws ApiException 열린 제안이 아니면 INVALID_STATE
     */
    public void reject(String rejectReason, Instant at) {
        requireStatus(AssignmentStatus.PROPOSED);
        this.status = AssignmentStatus.REJECTED;
        this.responseReason = rejectReason;
        this.respondedAt = at;
    }

    /**
     * 담당이 다른 사람에게 넘어가 끝낸다(ACCEPTED → SUPERSEDED).
     *
     * @throws ApiException 수락한 담당이 아니면 INVALID_STATE
     */
    public void supersede(Instant at) {
        requireStatus(AssignmentStatus.ACCEPTED);
        this.status = AssignmentStatus.SUPERSEDED;
        this.endedAt = at;
    }

    // 상태 전이 전에 지금 상태를 확인한다. 끝난 제안이 되살아나지 않게 한다
    private void requireStatus(AssignmentStatus required) {
        if (status != required) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
    }

    public long getTaskId() {
        return taskId;
    }

    public long getMemberId() {
        return memberId;
    }

    public AssignmentStatus getStatus() {
        return status;
    }

    public String getReason() {
        return reason;
    }

    public ScoreSnapshot getScoreSnapshot() {
        return scoreSnapshot;
    }

    public boolean isVolunteered() {
        return volunteered;
    }

    public Instant getProposedAt() {
        return proposedAt;
    }

    public Instant getRespondedAt() {
        return respondedAt;
    }

    public Instant getEndedAt() {
        return endedAt;
    }

    public String getResponseReason() {
        return responseReason;
    }
}
