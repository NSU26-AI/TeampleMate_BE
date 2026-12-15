/*
 * 회의 포트의 임시 기본 빈을 등록한다. 진짜 어댑터가 컴포넌트로 있으면 이 빈은 만들어지지 않는다
 * (MeetingJobConfig와 같은 방식: 조건은 @Bean 메서드에 둬야 스캔이 끝난 뒤 정확히 평가된다).
 */
package com.teamplemate.meeting.port;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class MeetingPortConfig {

    @Bean
    @ConditionalOnMissingBean(MeetingCandidatePort.class)
    MeetingCandidatePort unavailableMeetingCandidateAdapter() {
        return new UnavailableMeetingCandidateAdapter();
    }

    @Bean
    @ConditionalOnMissingBean(BlockedTaskPort.class)
    BlockedTaskPort noBlockedTaskAdapter() {
        return new NoBlockedTaskAdapter();
    }
}
