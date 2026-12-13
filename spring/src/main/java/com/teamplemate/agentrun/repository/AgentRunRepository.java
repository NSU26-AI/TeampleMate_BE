/* 에이전트 실행 저장소. agentrun 도메인의 서비스만 쓴다. */
package com.teamplemate.agentrun.repository;

import com.teamplemate.agentrun.entity.AgentRun;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AgentRunRepository extends JpaRepository<AgentRun, Long> {
}
