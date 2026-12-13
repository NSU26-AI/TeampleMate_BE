/* 업무 변경 기록 저장소. task 도메인의 서비스만 쓴다. */
package com.teamplemate.task.repository;

import com.teamplemate.task.entity.TaskEvent;
import org.springframework.data.jpa.repository.JpaRepository;

public interface TaskEventRepository extends JpaRepository<TaskEvent, Long> {
}
