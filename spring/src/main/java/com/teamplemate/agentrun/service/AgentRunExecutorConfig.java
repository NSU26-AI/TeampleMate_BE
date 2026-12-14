/*
 * 에이전트 실행용 비동기 실행기 설정(이슈 #34). @EnableAsync를 여기서 켠다.
 * core 2 / max 2 / queue 20: AI 호출은 길고 무거우므로 동시에 2개만 돌리고 20개까지 대기시킨다(CLAUDE.md 3절,
 * "제한된 ThreadPoolTaskExecutor"). 가득 차면 기본 거절 정책(AbortPolicy)이 TaskRejectedException을 던지고,
 * RunQueuedListener가 그 실행을 FAILED로 닫아 조용히 사라지지 않게 한다.
 */
package com.teamplemate.agentrun.service;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.task.ThreadPoolTaskExecutorBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration
@EnableAsync
public class AgentRunExecutorConfig {

    private static final Logger log = LoggerFactory.getLogger(AgentRunExecutorConfig.class);

    // 꺼져 있으면 start가 만든 실행이 QUEUED로 남는다. 운영에서 실수로 꺼진 것을 알아채도록 시작 때 경고한다
    private final boolean autoStart;

    public AgentRunExecutorConfig(@Value("${teamplemate.agent-run.auto-start:true}") boolean autoStart) {
        this.autoStart = autoStart;
    }

    @PostConstruct
    void warnIfAutoStartDisabled() {
        if (!autoStart) {
            log.warn("teamplemate.agent-run.auto-start=false: 새 에이전트 실행이 자동으로 시작되지 않고 QUEUED로 남습니다.");
        }
    }

    /**
     * 기본 실행기. 실행기 빈이 agentRunExecutor 하나뿐이면 Boot의 기본 applicationTaskExecutor가 물러나,
     * qualifier 없는 @Async와 MVC 비동기가 2스레드짜리 AI 실행 풀로 몰린다. 그래서 기본 실행기를
     * 명시적으로 두어(@Primary) AI 실행기와 풀을 나눠 쓰지 않게 한다. 설정값은 Boot 빌더의 기본값을 따른다.
     */
    @Bean(name = "applicationTaskExecutor")
    @Primary
    public ThreadPoolTaskExecutor applicationTaskExecutor(ThreadPoolTaskExecutorBuilder builder) {
        return builder.build();
    }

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
