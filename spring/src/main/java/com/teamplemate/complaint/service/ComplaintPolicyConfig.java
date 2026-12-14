/*
 * complaint 도메인의 계산·검사 정책 객체를 빈으로 등록한다. 정책 클래스는 스프링을 모르는 순수 Java라 여기서 만든다.
 */
package com.teamplemate.complaint.service;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class ComplaintPolicyConfig {

    @Bean
    RuleProposalPolicy ruleProposalPolicy() {
        return new RuleProposalPolicy();
    }

    @Bean
    ComplaintEvidencePolicy complaintEvidencePolicy() {
        return new ComplaintEvidencePolicy();
    }

    @Bean
    RulePublishPolicy rulePublishPolicy() {
        return new RulePublishPolicy();
    }

    @Bean
    BatchTimePolicy batchTimePolicy() {
        return new BatchTimePolicy();
    }
}
