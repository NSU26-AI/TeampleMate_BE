/* 담당 제안 저장소. task 도메인의 서비스만 쓴다. */
package com.teamplemate.task.repository;

import com.teamplemate.task.entity.AssignmentStatus;
import com.teamplemate.task.entity.TaskAssignment;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface TaskAssignmentRepository extends JpaRepository<TaskAssignment, Long> {

    /** 업무의 모든 제안(오래된 순). */
    List<TaskAssignment> findByTaskIdOrderById(long taskId);

    boolean existsByTaskIdAndStatus(long taskId, AssignmentStatus status);
}
