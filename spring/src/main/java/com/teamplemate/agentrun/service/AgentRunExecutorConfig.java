/*
 * 에이전트 실행용 비동기 실행기 설정(이슈 #34). @EnableAsync를 여기서 켠다.
 * core 2 / max 2 / queue 20: AI 호출은 길고 무거우므로 동시에 2개만 돌리고 20개까지 대기시킨다(CLAUDE.md 3절,
 * "제한된 ThreadPoolTaskExecutor"). 가득 차면 기본 거절 정책(AbortPolicy)이 TaskRejectedException을 던지고,
 * RunQueuedListener가 그 실행을 FAILED로 닫아 조용히 사라지지 않게 한다.
 */
package com.teamplemate.agentrun.service;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration
@EnableAsync
public class AgentRunExecutorConfig {

    @Bean(name = "agentRunExecutor")
    public ThreadPoolTaskExecutor agentRunExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(20);
        executor.setThreadNamePrefix("agent-run-");
        // 거절 정책은 기본값(AbortPolicy)을 그대로 쓴다: 포화 시 TaskRejectedException
        return executor;
    }
}
