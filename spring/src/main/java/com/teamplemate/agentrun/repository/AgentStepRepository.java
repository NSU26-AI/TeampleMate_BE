/* 도구 호출 기록 저장소. agentrun 도메인의 서비스만 쓴다. */
package com.teamplemate.agentrun.repository;

import com.teamplemate.agentrun.entity.AgentStep;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AgentStepRepository extends JpaRepository<AgentStep, Long> {

    /** 이 실행에서 지금까지 기록한 도구 호출 수. */
    int countByRunId(long runId);

    /** 그중 쓰기 도구 호출 수. */
    int countByRunIdAndWriteTrue(long runId);

    /** 이 실행의 도구 호출을 호출 순번대로. */
    List<AgentStep> findByRunIdOrderBySequence(long runId);

    Optional<AgentStep> findByRunIdAndSequence(long runId, int sequence);
}
