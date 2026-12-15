package com.teamplemate.assignment.service;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

@Configuration(proxyBeanMethods = false)
public class AssignmentExecutorConfig {
    @Bean(name = "assignmentExecutor")
    public ThreadPoolTaskExecutor assignmentExecutor() {
        var executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2); executor.setMaxPoolSize(2); executor.setQueueCapacity(20);
        executor.setThreadNamePrefix("assignment-"); return executor;
    }
}
