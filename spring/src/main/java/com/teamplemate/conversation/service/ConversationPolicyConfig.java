/*
 * conversation 도메인의 순수 계산 정책을 스프링 빈으로 등록한다(TaskPolicyConfig와 같은 방식).
 * RiskyTaskService, FollowupService가 생성자로 주입받아 쓴다.
 */
package com.teamplemate.conversation.service;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class ConversationPolicyConfig {

    @Bean
    TaskRiskPolicy taskRiskPolicy() {
        return new TaskRiskPolicy();
    }

    @Bean
    FollowupLimitPolicy followupLimitPolicy() {
        return new FollowupLimitPolicy();
    }
}
