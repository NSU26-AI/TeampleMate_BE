/*
 * 도구 호출 한 건의 감사 기록(ERD agent_steps). 도구를 실행하기 전에 자리를 예약하고 끝나면 결과를 적는다.
 * 호출 한도(도구 8회·쓰기 3회)를 이 행들로 센다. 원본 입출력은 저장하지 않는다.
 */
package com.teamplemate.agentrun.entity;

import com.teamplemate.shared.entity.BaseEntity;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

@Entity
@Table(name = "agent_steps")
public class AgentStep extends BaseEntity {

    // 예약만 하고 아직 끝나지 않은 상태의 결과 코드
    private static final String IN_PROGRESS = "IN_PROGRESS";

    @Column(nullable = false, updatable = false)
    private long runId;

    @Column(nullable = false, updatable = false)
    private int sequence;

    @Column(nullable = false, length = 100, updatable = false)
    private String toolName;

    @Column(nullable = false, length = 500, updatable = false)
    private String reasonSummary;

    @Column(nullable = false, length = 80)
    private String resultCode;

    @Column(name = "is_write", nullable = false, updatable = false)
    private boolean write;

    /** JPA가 DB에서 읽을 때만 쓴다. */
    protected AgentStep() {
    }

    /**
     * 도구 호출 자리를 예약한다. 결과 코드는 IN_PROGRESS다.
     *
     * @param sequence      실행 안의 호출 순번
     * @param reasonSummary 이 도구를 고른 짧은 이유(500자 이내)
     * @param write         쓰기 도구인지
     */
    public static AgentStep reserve(long runId, int sequence, String toolName, String reasonSummary,
            boolean write) {
        AgentStep step = new AgentStep();
        step.runId = runId;
        step.sequence = sequence;
        step.toolName = toolName;
        step.reasonSummary = reasonSummary;
        step.write = write;
        step.resultCode = IN_PROGRESS;
        return step;
    }

    /**
     * 도구가 끝난 뒤 성공 또는 거절 코드를 적는다. 한 번 적은 감사 기록은 덮어쓰지 않는다.
     *
     * @throws ApiException 이미 끝난 기록이면 INVALID_STATE
     */
    public void complete(String resultCode) {
        if (!IN_PROGRESS.equals(this.resultCode)) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        this.resultCode = resultCode;
    }

    /** 도구가 성공했는지. 거절됐거나 아직 끝나지 않았으면 false. */
    public boolean succeeded() {
        // ToolCallAspect가 성공한 호출에 적는 코드
        return "OK".equals(resultCode);
    }

    public long getRunId() {
        return runId;
    }

    public int getSequence() {
        return sequence;
    }

    public String getToolName() {
        return toolName;
    }

    public String getReasonSummary() {
        return reasonSummary;
    }

    public String getResultCode() {
        return resultCode;
    }

    public boolean isWrite() {
        return write;
    }
}
