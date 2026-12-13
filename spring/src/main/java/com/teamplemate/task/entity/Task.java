/*
 * 할 일 Aggregate(ERD tasks, F-10). task 도메인의 서비스가 만들고 상태를 바꾼다.
 * 단계(TaskStep), 담당 제안(TaskAssignment), 이력(TaskEvent)은 연관관계 없이 taskId로만 이어진다.
 * 방, 회의, 마일스톤은 A 도메인이라 ID만 가진다.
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
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.List;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "tasks")
public class Task extends BaseEntity {

    // API의 version 최소값이 1이다(openapi Task.version)
    private static final int FIRST_VERSION = 1;

    @Column(nullable = false, updatable = false)
    private long roomId;

    private Long meetingId;

    private Long milestoneId;

    @Column(nullable = false, length = 200)
    private String title;

    @Column(columnDefinition = "text")
    private String description;

    // @JdbcTypeCode(SqlTypes.JSON): 자바 객체를 JSON으로 바꿔 jsonb 컬럼에 저장한다
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false)
    private List<String> requiredSkills;

    @Column(nullable = false)
    private int estimatedMinutes;

    @Column(nullable = false)
    private Instant dueAt;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private TaskStatus status;

    private Long currentAssignmentId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20, updatable = false)
    private TaskSource source;

    @Column(name = "is_active", nullable = false)
    private boolean active;

    // @Version: UPDATE할 때마다 1 올리고, 그사이 다른 트랜잭션이 고쳤으면 실패시킨다(낙관적 잠금)
    @Version
    @Column(nullable = false)
    private int version;

    @Column(updatable = false)
    private Long originJobId;

    @Column(length = 100, updatable = false)
    private String originCandidateKey;

    /** JPA가 DB에서 읽을 때만 쓴다. */
    protected Task() {
    }

    /**
     * 새 할 일을 만든다. 상태는 TODO이고 담당자는 없다.
     * 담당은 제안을 수락해야 생긴다(ERD: 최초 제안만으로 설정 금지).
     *
     * @param meetingId          회의에서 나온 업무가 아니면 null
     * @param milestoneId        연결한 단계가 없으면 null
     * @param description        없으면 null
     * @param active             계획 초안 업무만 false
     * @param originJobId        회의록 작업에서 나온 업무가 아니면 null
     * @param originCandidateKey originJobId와 함께 중복 생성을 막는 후보 키. 없으면 null
     */
    public static Task create(long roomId, Long meetingId, Long milestoneId, String title, String description,
            List<String> requiredSkills, int estimatedMinutes, Instant dueAt, TaskSource source, boolean active,
            Long originJobId, String originCandidateKey) {
        Task task = new Task();
        task.roomId = roomId;
        task.meetingId = meetingId;
        task.milestoneId = milestoneId;
        task.title = title;
        task.description = description;
        task.requiredSkills = List.copyOf(requiredSkills);
        task.estimatedMinutes = estimatedMinutes;
        task.dueAt = dueAt;
        task.status = TaskStatus.TODO;
        task.source = source;
        task.active = active;
        task.version = FIRST_VERSION;
        task.originJobId = originJobId;
        task.originCandidateKey = originCandidateKey;
        return task;
    }

    /**
     * 수락한 담당 제안을 현재 담당으로 가리킨다.
     *
     * @param assignmentId ACCEPTED 상태인 task_assignments 행의 ID
     * @throws ApiException 완료했거나 취소된 업무면 INVALID_STATE
     */
    public void assign(long assignmentId) {
        requireAssignable();
        this.currentAssignmentId = assignmentId;
    }

    /**
     * 새 담당을 정할 수 있는 업무인지 확인한다. 완료(DONE)한 업무는 누가 했는지가 기여 근거라서
     * 담당을 바꾸지 않는다. 단계를 해제해 다시 연 뒤에는 정할 수 있다.
     *
     * @throws ApiException 완료했거나 취소된 업무면 INVALID_STATE(409)
     */
    public void requireAssignable() {
        requireOpen();
        if (status == TaskStatus.DONE) {
            throw new ApiException(ErrorCode.INVALID_STATE, "완료한 할 일의 담당은 바꿀 수 없습니다.");
        }
    }

    /**
     * 사람이 고친 내용(A059)을 반영한다. 바꾸지 않는 항목에는 지금 값을 그대로 넘긴다.
     * 상태는 여기서 바꾸지 않는다(단계 체크로만 정해진다).
     *
     * @throws ApiException 취소된 업무면 INVALID_STATE
     */
    public void edit(String newTitle, String newDescription, List<String> newRequiredSkills,
            int newEstimatedMinutes, Instant newDueAt) {
        requireOpen();
        this.title = newTitle;
        this.description = newDescription;
        this.requiredSkills = List.copyOf(newRequiredSkills);
        this.estimatedMinutes = newEstimatedMinutes;
        this.dueAt = newDueAt;
    }

    /**
     * 체크리스트로 계산한 상태를 반영한다. 값은 TaskProgressPolicy.status의 결과를 넘긴다.
     *
     * @throws ApiException 취소된 업무면 INVALID_STATE
     */
    public void applyProgress(TaskStatus progress) {
        requireOpen();
        this.status = progress;
    }

    /**
     * 단계처럼 다른 테이블만 바뀐 경우에도 업무의 version이 올라가게 한다.
     * 그래야 지난 version으로 온 요청을 409로 거절할 수 있다.
     *
     * @param at 지금 시각
     */
    public void touch(Instant at) {
        markUpdated(at);
    }

    /**
     * 변경할 수 있는 업무인지 확인한다. 완료(DONE)한 업무는 다시 열 수 있으므로 막지 않는다.
     *
     * @throws ApiException 취소된 업무면 INVALID_STATE(409)
     */
    public void requireOpen() {
        if (status == TaskStatus.CANCELLED) {
            throw new ApiException(ErrorCode.INVALID_STATE, "취소된 할 일은 변경할 수 없습니다.");
        }
    }

    public long getRoomId() {
        return roomId;
    }

    public Long getMeetingId() {
        return meetingId;
    }

    public Long getMilestoneId() {
        return milestoneId;
    }

    public String getTitle() {
        return title;
    }

    public String getDescription() {
        return description;
    }

    public List<String> getRequiredSkills() {
        return List.copyOf(requiredSkills);
    }

    public int getEstimatedMinutes() {
        return estimatedMinutes;
    }

    public Instant getDueAt() {
        return dueAt;
    }

    public TaskStatus getStatus() {
        return status;
    }

    public Long getCurrentAssignmentId() {
        return currentAssignmentId;
    }

    public TaskSource getSource() {
        return source;
    }

    public boolean isActive() {
        return active;
    }

    public int getVersion() {
        return version;
    }

    public Long getOriginJobId() {
        return originJobId;
    }

    public String getOriginCandidateKey() {
        return originCandidateKey;
    }
}
