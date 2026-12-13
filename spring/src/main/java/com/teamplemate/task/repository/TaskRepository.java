/*
 * 할 일 저장소. task 도메인의 서비스만 쓴다(다른 도메인은 task의 서비스를 호출한다).
 * 조회에는 항상 roomId를 함께 걸어 다른 방의 업무가 보이지 않게 한다(CLAUDE.md 6절, 404).
 */
package com.teamplemate.task.repository;

import com.teamplemate.task.entity.Task;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface TaskRepository extends JpaRepository<Task, Long> {

    Optional<Task> findByIdAndRoomId(long id, long roomId);

    /**
     * 업무 행을 잠그고 읽는다(SELECT ... FOR UPDATE). 같은 업무의 담당 응답이 동시에 오면
     * 뒤 요청은 앞 트랜잭션이 끝날 때까지 기다린다(ERD 4절). 트랜잭션 안에서만 부를 수 있다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from Task t where t.id = :taskId and t.roomId = :roomId")
    Optional<Task> findForUpdate(@Param("taskId") long taskId, @Param("roomId") long roomId);
}
