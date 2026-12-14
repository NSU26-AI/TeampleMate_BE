/*
 * 에이전트 실행 한 번(ERD agent_runs). 트리거가 생기면 agentrun 도메인이 만들고 상태를 바꾼다.
 * 같은 방의 같은 사건(trigger_kind + trigger_key)은 DB의 UNIQUE가 한 번만 허용한다.
 */
package com.teamplemate.agentrun.entity;

import com.teamplemate.agentrun.service.TriggerType;
import com.teamplemate.shared.entity.BaseEntity;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.time.Instant;

@Entity
@Table(name = "agent_runs")
public class AgentRun extends BaseEntity {

    @Column(nullable = false, updatable = false)
    private long roomId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30, updatable = false)
    private TriggerType triggerKind;

    @Column(nullable = false, length = 150, updatable = false)
    private String triggerKey;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private RunStatus status;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20, updatable = false)
    private RunVisibility visibility;

    // PRIVATE 실행의 소유자. TEAM 실행은 null
    @Column(updatable = false)
    private Long privateMemberId;

    @Column(nullable = false, length = 150, updatable = false)
    private String checkpointThreadId;

    private Instant endedAt;

    /** JPA가 DB에서 읽을 때만 쓴다. */
    protected AgentRun() {
    }

    /**
     * 대기 중(QUEUED)인 새 실행을 만든다.
     * 체크포인트 ID는 방 공개 실행이면 {@code room-<방>}, 비공개면 {@code room-<방>-member-<소유자>}다.
     * 팀 대화의 기억과 고충 처리의 기억이 섞이지 않게 하려는 것이다(ERD agent_runs).
     *
     * @param triggerKey      같은 사건의 중복 실행을 막는 키
     * @param privateMemberId PRIVATE이면 필수, TEAM이면 null
     * @throws IllegalArgumentException 공개 범위와 소유자가 맞지 않으면
     */
    public static AgentRun queue(long roomId, TriggerType trigger, String triggerKey,
            RunVisibility visibility, Long privateMemberId) {
        if ((visibility == RunVisibility.PRIVATE) != (privateMemberId != null)) {
            throw new IllegalArgumentException("PRIVATE 실행에만 소유자가 있어야 합니다");
        }
        AgentRun run = new AgentRun();
        run.roomId = roomId;
        run.triggerKind = trigger;
        run.triggerKey = triggerKey;
        run.status = RunStatus.QUEUED;
        run.visibility = visibility;
        run.privateMemberId = privateMemberId;
        run.checkpointThreadId = privateMemberId == null
                ? "room-" + roomId
                : "room-" + roomId + "-member-" + privateMemberId;
        return run;
    }

    /** 도구를 부를 수 있는 상태인지. 끝났거나 승인을 기다리며 멈춘(INTERRUPTED) 실행은 부를 수 없다(API 명세 6절). */
    public boolean acceptsToolCalls() {
        return status == RunStatus.QUEUED || status == RunStatus.RUNNING;
    }

    /**
     * 실행을 시작한다(QUEUED → RUNNING).
     *
     * @throws ApiException 대기 중이 아니면 INVALID_STATE
     */
    public void markRunning() {
        if (status != RunStatus.QUEUED) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        this.status = RunStatus.RUNNING;
    }

    /**
     * 사람의 응답(승인 등)을 기다리며 멈춘다(QUEUED 또는 RUNNING → INTERRUPTED).
     * 끝난 것이 아니라 종료 시각은 적지 않는다.
     *
     * @throws ApiException 이미 끝났거나 멈춘 실행이면 INVALID_STATE
     */
    public void markInterrupted() {
        if (!acceptsToolCalls()) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        this.status = RunStatus.INTERRUPTED;
    }

    /**
     * 사람의 응답이 와서 멈췄던 실행을 다시 돌린다(INTERRUPTED → RUNNING). API 명세 6절에 따라 승인 응답으로만 재개한다.
     * 도구 호출 기록(agent_steps)은 그대로라 8회·쓰기 3회 한도는 이어서 센다(ERD "에이전트·리포트").
     *
     * @throws ApiException 멈춘 실행이 아니면 INVALID_STATE
     */
    public void markResumed() {
        if (status != RunStatus.INTERRUPTED) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        this.status = RunStatus.RUNNING;
    }

    /**
     * 멈춘 실행을 재개하지 않고 끝낸다(INTERRUPTED → SUCCEEDED). 승인 거절·만료처럼 더 돌릴 일이 없을 때다.
     *
     * @param at 종료 시각(방 시계)
     * @throws ApiException 멈춘 실행이 아니면 INVALID_STATE
     */
    public void closeInterrupted(Instant at) {
        if (status != RunStatus.INTERRUPTED) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        this.status = RunStatus.SUCCEEDED;
        this.endedAt = at;
    }

    /**
     * 도구 호출 한도를 넘겨 끝낸다(QUEUED 또는 RUNNING → LIMITED).
     * 아직 시작 표시를 하지 않은 실행도 도구를 부를 수 있어 QUEUED에서도 허용한다.
     *
     * @param at 종료 시각(방 시계)
     * @throws ApiException 이미 끝났거나 멈춘 실행이면 INVALID_STATE
     */
    public void markLimited(Instant at) {
        if (!acceptsToolCalls()) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        this.status = RunStatus.LIMITED;
        this.endedAt = at;
    }

    /**
     * 정상 종료로 닫는다(QUEUED 또는 RUNNING → SUCCEEDED).
     *
     * @param at 종료 시각(방 시계)
     * @throws ApiException 이미 끝났거나 멈춘 실행이면 INVALID_STATE
     */
    public void markSucceeded(Instant at) {
        close(RunStatus.SUCCEEDED, at);
    }

    /**
     * 실패로 닫는다(QUEUED 또는 RUNNING → FAILED). 스레드풀이 가득 차 시작도 못 한 QUEUED 실행도 닫을 수 있어야 한다.
     *
     * @param at 종료 시각(방 시계)
     * @throws ApiException 이미 끝났거나 멈춘 실행이면 INVALID_STATE
     */
    public void markFailed(Instant at) {
        close(RunStatus.FAILED, at);
    }

    /** 살아 있는(QUEUED, RUNNING) 실행만 종료 상태로 바꾸고 종료 시각을 적는다. */
    private void close(RunStatus target, Instant at) {
        if (!acceptsToolCalls()) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        this.status = target;
        this.endedAt = at;
    }

    public long getRoomId() {
        return roomId;
    }

    public TriggerType getTriggerKind() {
        return triggerKind;
    }

    public String getTriggerKey() {
        return triggerKey;
    }

    public RunStatus getStatus() {
        return status;
    }

    public RunVisibility getVisibility() {
        return visibility;
    }

    public Long getPrivateMemberId() {
        return privateMemberId;
    }

    public String getCheckpointThreadId() {
        return checkpointThreadId;
    }

    public Instant getEndedAt() {
        return endedAt;
    }
}
