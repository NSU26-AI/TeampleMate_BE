/* 도구 호출 기록 저장소. agentrun 도메인의 서비스만 쓴다. */
package com.teamplemate.agentrun.repository;

import com.teamplemate.agentrun.entity.AgentStep;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AgentStepRepository extends JpaRepository<AgentStep, Long> {
}
