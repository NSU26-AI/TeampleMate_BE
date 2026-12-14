/*
 * task 도메인의 순수 계산 정책을 스프링 빈으로 등록한다.
 * 정책 클래스에는 스프링 애노테이션을 붙이지 않고(DB·컨테이너 없이 단위 테스트), 여기서만 연결한다.
 * TaskQueryService(진행률·지연)와 TaskAssignmentService(배분 점수), WorkloadService(기간 몫)가 생성자로 주입받아 쓴다.
 */
package com.teamplemate.task.service;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

// proxyBeanMethods = false: @Bean 메서드끼리 서로 부르지 않으므로 설정 클래스를 프록시로 감싸지 않는다
@Configuration(proxyBeanMethods = false)
public class TaskPolicyConfig {

    @Bean
    TaskProgressPolicy taskProgressPolicy() {
        return new TaskProgressPolicy();
    }

    @Bean
    AssignmentScorePolicy assignmentScorePolicy() {
        return new AssignmentScorePolicy();
    }

    @Bean
    WorkloadPolicy workloadPolicy() {
        return new WorkloadPolicy();
    }
}
