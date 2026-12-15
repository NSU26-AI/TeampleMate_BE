/* 업무와 평가 항목의 연결 저장소. task 도메인의 서비스만 쓴다. */
package com.teamplemate.task.repository;

import com.teamplemate.task.entity.TaskRubricLink;
import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface TaskRubricLinkRepository extends JpaRepository<TaskRubricLink, Long> {

    interface ReadinessLink {
        Long getRubricItemId();
        Long getTaskId();
        boolean getCompleted();
    }

    /** 여러 업무의 평가 항목 연결을 저장한 순서대로 읽는다. */
    List<TaskRubricLink> findByTaskIdInOrderById(Collection<Long> taskIds);

    @Query(value = """
            SELECT l.rubric_item_id AS "rubricItemId", t.id AS "taskId", (t.status = 'DONE') AS completed
            FROM task_rubric_links l JOIN tasks t ON t.id = l.task_id
            WHERE t.room_id = :roomId AND t.is_active = true AND t.status <> 'CANCELLED'
                AND l.rubric_item_id IN (:rubricItemIds)
            ORDER BY l.rubric_item_id, t.id
            """, nativeQuery = true)
    List<ReadinessLink> findReadinessLinks(@Param("roomId") long roomId,
            @Param("rubricItemIds") Collection<Long> rubricItemIds);
}
