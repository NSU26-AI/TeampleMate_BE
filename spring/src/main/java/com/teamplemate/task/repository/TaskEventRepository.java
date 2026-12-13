/* 업무 변경 기록 저장소. task 도메인의 서비스만 쓴다. */
package com.teamplemate.task.repository;

import com.teamplemate.task.entity.TaskEvent;
import java.util.List;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;

public interface TaskEventRepository extends JpaRepository<TaskEvent, Long> {

    /** 업무의 이력 중 beforeId보다 먼저 쌓인 것을 최신순으로 limit건 읽는다. */
    List<TaskEvent> findByTaskIdAndIdLessThanOrderByIdDesc(long taskId, long beforeId, Limit limit);
}
