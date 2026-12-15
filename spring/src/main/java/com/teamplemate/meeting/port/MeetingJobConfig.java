/*
 * MeetingJobPort의 기본 빈을 등록한다.
 * 진짜 어댑터(#78 병합 뒤)가 컴포넌트로 있으면 이 임시 빈은 만들어지지 않는다(@ConditionalOnMissingBean).
 * 조건은 @Component가 아니라 @Bean 메서드에 둔다. 컴포넌트 스캔이 모두 끝난 뒤에 평가돼야 "진짜 빈이 있는지"가 정확하다.
 */
package com.teamplemate.meeting.port;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class MeetingJobConfig {

    @Bean
    @ConditionalOnMissingBean(MeetingJobPort.class)
    MeetingJobPort unavailableMeetingJobAdapter() {
        return new UnavailableMeetingJobAdapter();
    }
}
