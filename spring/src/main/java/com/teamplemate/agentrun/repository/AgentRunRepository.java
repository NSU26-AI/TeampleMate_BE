/* 에이전트 실행 저장소. agentrun 도메인의 서비스만 쓴다. */
package com.teamplemate.agentrun.repository;

import com.teamplemate.agentrun.entity.AgentRun;
import com.teamplemate.agentrun.service.TriggerType;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AgentRunRepository extends JpaRepository<AgentRun, Long> {

    /** 같은 사건의 실행(UNIQUE room_id + trigger_kind + trigger_key). */
    Optional<AgentRun> findByRoomIdAndTriggerKindAndTriggerKey(long roomId, TriggerType triggerKind,
            String triggerKey);

    /** 방을 따지지 않고 행 잠금으로 읽는다. 서버 안에서 실행의 상태를 바꿀 때만 쓴다(권한 확인용이 아니다). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from AgentRun r where r.id = :id")
    Optional<AgentRun> findByIdForUpdate(@Param("id") long id);

    /** 그 방의 실행을 행 잠금(SELECT ... FOR UPDATE)으로 읽는다. 다른 방의 실행은 없는 것으로 본다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from AgentRun r where r.id = :id and r.roomId = :roomId")
    Optional<AgentRun> findForUpdate(@Param("id") long id, @Param("roomId") long roomId);
}
