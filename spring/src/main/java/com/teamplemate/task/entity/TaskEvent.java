/*
 * 업무 변경 기록 한 건(ERD task_events). 기여 리포트의 근거라서 만든 뒤에는 고치지 않는다.
 * task 도메인의 서비스가 업무를 바꾸는 것과 같은 트랜잭션에서 저장한다.
 */
package com.teamplemate.task.entity;

import com.teamplemate.shared.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.hibernate.annotations.Immutable;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

// @Immutable: Hibernate가 이 엔티티의 UPDATE를 보내지 않는다
@Immutable
@Entity
@Table(name = "task_events")
public class TaskEvent extends BaseEntity {

    @Column(nullable = false)
    private long taskId;

    // 시스템이 바꾼 것이면 null
    private Long actorMemberId;

    // 에이전트 실행 기록(agent_runs)은 다음 작업에서 만든다. 그 전에는 항상 null이다
    private Long agentRunId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 40)
    private TaskEventKind kind;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false)
    private Map<String, Object> payload;

    @Column(nullable = false)
    private Instant occurredAt;

    /** JPA가 DB에서 읽을 때만 쓴다. */
    protected TaskEvent() {
    }

    /**
     * 사람 또는 시스템이 바꾼 기록을 만든다.
     *
     * @param actorMemberId 바꾼 팀원. 시스템이면 null
     * @param payload       변경 전후, 당시 담당자·마감·근거. 고충 원문은 넣지 않는다(ERD)
     * @param at            변경 시각
     */
    public static TaskEvent record(long taskId, Long actorMemberId, TaskEventKind kind,
            Map<String, Object> payload, Instant at) {
        TaskEvent event = new TaskEvent();
        event.taskId = taskId;
        event.actorMemberId = actorMemberId;
        event.kind = kind;
        // 변경 전 값이 없으면 null을 담을 수 있어야 해서 Map.copyOf 대신 LinkedHashMap으로 복사한다
        event.payload = new LinkedHashMap<>(payload);
        event.occurredAt = at;
        return event;
    }

    public long getTaskId() {
        return taskId;
    }

    public Long getActorMemberId() {
        return actorMemberId;
    }

    public Long getAgentRunId() {
        return agentRunId;
    }

    public TaskEventKind getKind() {
        return kind;
    }

    public Map<String, Object> getPayload() {
        return new LinkedHashMap<>(payload);
    }

    public Instant getOccurredAt() {
        return occurredAt;
    }
}
