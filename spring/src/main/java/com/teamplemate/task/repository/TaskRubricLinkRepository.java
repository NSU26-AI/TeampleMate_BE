/* 업무와 평가 항목의 연결 저장소. task 도메인의 서비스만 쓴다. */
package com.teamplemate.task.repository;

import com.teamplemate.task.entity.TaskRubricLink;
import org.springframework.data.jpa.repository.JpaRepository;

public interface TaskRubricLinkRepository extends JpaRepository<TaskRubricLink, Long> {
}
