/* 체크리스트 단계 저장소. task 도메인의 서비스만 쓴다. */
package com.teamplemate.task.repository;

import com.teamplemate.task.entity.TaskStep;
import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface TaskStepRepository extends JpaRepository<TaskStep, Long> {

    /** 여러 업무의 단계를 화면 순서대로 읽는다. */
    List<TaskStep> findByTaskIdInOrderByPositionAscIdAsc(Collection<Long> taskIds);
}
