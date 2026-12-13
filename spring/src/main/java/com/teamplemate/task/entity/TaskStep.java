/*
 * 할 일의 체크리스트 한 단계(ERD task_steps). task 도메인의 서비스가 만들고 체크한다.
 * 단계를 바꾼 뒤 업무의 상태와 version을 갱신하는 것은 서비스의 몫이다(Task.applyProgress, Task.touch).
 */
package com.teamplemate.task.entity;

import com.teamplemate.shared.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.time.Instant;

@Entity
@Table(name = "task_steps")
public class TaskStep extends BaseEntity {

    @Column(nullable = false, updatable = false)
    private long taskId;

    @Column(nullable = false, length = 500)
    private String text;

    @Column(nullable = false)
    private int position;

    // 체크하지 않은 단계는 아래 두 값이 모두 null이다
    private Instant completedAt;

    private Long completedByMemberId;

    /** JPA가 DB에서 읽을 때만 쓴다. */
    protected TaskStep() {
    }

    /**
     * 체크하지 않은 새 단계를 만든다.
     *
     * @param position 정렬 순서(0부터)
     */
    public static TaskStep create(long taskId, String text, int position) {
        TaskStep step = new TaskStep();
        step.taskId = taskId;
        step.text = text;
        step.position = position;
        return step;
    }

    /** 완료로 표시하고 누가 언제 확인했는지 남긴다. */
    public void check(long memberId, Instant at) {
        this.completedByMemberId = memberId;
        this.completedAt = at;
    }

    /** 완료 표시를 지운다. 과거 기록은 task_events에 남는다. */
    public void uncheck() {
        this.completedByMemberId = null;
        this.completedAt = null;
    }

    public void rename(String newText) {
        this.text = newText;
    }

    public void moveTo(int newPosition) {
        this.position = newPosition;
    }

    public long getTaskId() {
        return taskId;
    }

    public String getText() {
        return text;
    }

    public int getPosition() {
        return position;
    }

    public Instant getCompletedAt() {
        return completedAt;
    }

    public Long getCompletedByMemberId() {
        return completedByMemberId;
    }
}
