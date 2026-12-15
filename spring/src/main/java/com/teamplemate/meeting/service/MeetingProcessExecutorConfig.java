/*
 * 회의 녹음 정리용 비동기 실행기 설정. 이슈 #91.
 * core 1 / max 2 / queue 5: 전사와 추출은 길고 무겁고 AI 서버 한 대가 받으므로 동시에 많이 돌리지 않는다.
 * 대기열(5)이 가득 찬 뒤에야 스레드가 2개로 늘어난다(ThreadPoolTaskExecutor의 동작).
 * 가득 차면 기본 거절 정책(AbortPolicy)이 TaskRejectedException을 던지고, RecordingProcessService가 그 작업을 FAILED로 닫는다
 * (CLAUDE.md 3절 "제한된 ThreadPoolTaskExecutor"). @EnableAsync는 AgentRunExecutorConfig가 이미 켰다.
 */
package com.teamplemate.meeting.service;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration(proxyBeanMethods = false)
public class MeetingProcessExecutorConfig {

    @Bean(name = "meetingProcessExecutor")
    public ThreadPoolTaskExecutor meetingProcessExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(5);
        executor.setThreadNamePrefix("meeting-process-");
        // 거절 정책은 기본값(AbortPolicy)을 그대로 쓴다: 포화 시 TaskRejectedException
        return executor;
    }
}
