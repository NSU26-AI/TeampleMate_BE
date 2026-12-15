/* 업무 변경 기록 저장소. task 도메인의 서비스만 쓴다. */
package com.teamplemate.task.repository;

import com.teamplemate.task.entity.TaskEvent;
import java.util.List;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface TaskEventRepository extends JpaRepository<TaskEvent, Long> {

    /** 업무의 이력 중 beforeId보다 먼저 쌓인 것을 최신순으로 limit건 읽는다. */
    List<TaskEvent> findByTaskIdAndIdLessThanOrderByIdDesc(long taskId, long beforeId, Limit limit);

    /** 방의 모든 업무 이력을 (occurredAt, id) 오름차순으로 읽는다. 방은 tasks.room_id로 거른다. */
    @Query(value = """
            SELECT e.* FROM task_events e JOIN tasks t ON t.id = e.task_id
            WHERE t.room_id = :roomId ORDER BY e.occurred_at ASC, e.id ASC
            """, nativeQuery = true)
    List<TaskEvent> findByRoomIdOrderByOccurredAtAscIdAsc(@Param("roomId") long roomId);
}
