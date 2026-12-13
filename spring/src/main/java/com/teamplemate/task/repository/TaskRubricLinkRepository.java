/* 업무와 평가 항목의 연결 저장소. task 도메인의 서비스만 쓴다. */
package com.teamplemate.task.repository;

import com.teamplemate.task.entity.TaskRubricLink;
import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface TaskRubricLinkRepository extends JpaRepository<TaskRubricLink, Long> {

    /** 여러 업무의 평가 항목 연결을 저장한 순서대로 읽는다. */
    List<TaskRubricLink> findByTaskIdInOrderById(Collection<Long> taskIds);
}
