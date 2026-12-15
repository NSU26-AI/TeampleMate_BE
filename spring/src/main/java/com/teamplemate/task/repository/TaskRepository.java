/*
 * 할 일 저장소. task 도메인의 서비스만 쓴다(다른 도메인은 task의 서비스를 호출한다).
 * 조회에는 항상 roomId를 함께 걸어 다른 방의 업무가 보이지 않게 한다(CLAUDE.md 6절, 404).
 */
package com.teamplemate.task.repository;

import com.teamplemate.task.entity.Task;
import jakarta.persistence.LockModeType;
import com.teamplemate.task.entity.TaskStatus;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface TaskRepository extends JpaRepository<Task, Long>, JpaSpecificationExecutor<Task> {
    interface RoomStepCount {
        Long getRoomId();
        long getTotalSteps();
        long getCompletedSteps();
    }

    @Query(value = """
            SELECT t.room_id AS "roomId", count(s.id) AS "totalSteps",
                count(s.id) FILTER (WHERE s.completed_at IS NOT NULL) AS "completedSteps"
            FROM tasks t LEFT JOIN task_steps s ON s.task_id = t.id
            WHERE t.room_id IN (:roomIds) AND t.is_active = true AND t.status <> 'CANCELLED'
            GROUP BY t.room_id
            """, nativeQuery = true)
    List<RoomStepCount> countRoomSteps(@Param("roomIds") Collection<Long> roomIds);


    Optional<Task> findByIdAndRoomId(long id, long roomId);

    /** 회의록 확정을 다시 시도했는지 확인한다(작업 ID + 후보 키는 유일). */
    Optional<Task> findByOriginJobIdAndOriginCandidateKey(long originJobId, String originCandidateKey);

    /** 방의 활성 업무 중 주어진 상태가 아닌 것(ID 순). */
    List<Task> findByRoomIdAndActiveTrueAndStatusNotInOrderById(long roomId, Collection<TaskStatus> statuses);

    /**
     * 그 회의에서 나온 업무 중 담당 제안을 기다리는 것(MINUTES_READY 실행의 대상, 이슈 #85).
     * 활성이고, DONE·CANCELLED가 아니고, 담당 제안 행이 상태와 무관하게 하나도 없어야 한다
     * (거절된 제안의 다시 배분은 ASSIGNMENT_REJECTED 실행이 맡는다). 마감 빠른 순, 같으면 ID 순이다.
     */
    @Query("""
            select t from Task t
            where t.roomId = :roomId and t.meetingId = :meetingId and t.active = true
                and t.status not in (com.teamplemate.task.entity.TaskStatus.DONE,
                    com.teamplemate.task.entity.TaskStatus.CANCELLED)
                and not exists (select 1 from TaskAssignment a where a.taskId = t.id)
            order by t.dueAt, t.id
            """)
    List<Task> findUnofferedByMeeting(@Param("roomId") long roomId, @Param("meetingId") long meetingId);

    /**
     * 업무 행을 잠그고 읽는다(SELECT ... FOR UPDATE). 같은 업무의 담당 응답이 동시에 오면
     * 뒤 요청은 앞 트랜잭션이 끝날 때까지 기다린다(ERD 4절). 트랜잭션 안에서만 부를 수 있다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from Task t where t.id = :taskId and t.roomId = :roomId")
    Optional<Task> findForUpdate(@Param("taskId") long taskId, @Param("roomId") long roomId);
}
