/*
 * 정기 점검 스케줄러를 끄는 설정(teamplemate.agent.scheduling-enabled=false)의 수용 기준(이슈 #34 작업 7).
 * 막으려는 것: 테스트·개발 환경에서 정각마다 실행이 저절로 만들어져 AI 서버(무료 키)를 부르는 일.
 * 설정이 false면 HourlyRunScheduler Bean 자체가 없다(@Scheduled도 등록되지 않는다).
 * 파일 이름이 HourlySchedulerTest로 끝나 같은 패턴 실행에 함께 잡힌다.
 */
package com.teamplemate.agentrun;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.agentrun.service.HourlyRunScheduler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;

@SpringBootTest(properties = "teamplemate.agent.scheduling-enabled=false")
@Import({PostgresTestConfig.class, BFakePortConfig.class})
class DisabledHourlySchedulerTest {

    @Autowired
    ApplicationContext context;

    @Test
    @DisplayName("scheduling-enabled=false이면 HourlyRunScheduler Bean이 만들어지지 않는다")
    void schedulerBeanAbsentWhenDisabled() {
        assertThat(context.getBeansOfType(HourlyRunScheduler.class)).isEmpty();
    }
}
