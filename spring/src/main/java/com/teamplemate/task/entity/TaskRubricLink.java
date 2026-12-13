/*
 * 업무와 평가 항목의 연결 한 건(ERD task_rubric_links). 평가 항목은 A 도메인이라 ID만 가진다.
 * 같은 연결은 한 번만 저장된다(UNIQUE task_id + rubric_item_id).
 */
package com.teamplemate.task.entity;

import com.teamplemate.shared.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

@Entity
@Table(name = "task_rubric_links")
public class TaskRubricLink extends BaseEntity {

    @Column(nullable = false, updatable = false)
    private long taskId;

    @Column(nullable = false, updatable = false)
    private long rubricItemId;

    /** JPA가 DB에서 읽을 때만 쓴다. */
    protected TaskRubricLink() {
    }

    public static TaskRubricLink of(long taskId, long rubricItemId) {
        TaskRubricLink link = new TaskRubricLink();
        link.taskId = taskId;
        link.rubricItemId = rubricItemId;
        return link;
    }

    public long getTaskId() {
        return taskId;
    }

    public long getRubricItemId() {
        return rubricItemId;
    }
}
