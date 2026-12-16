/*
 * 서버 기동 때 기존 방을 모두 데모 방으로 바꾼다(이슈 #149). 플래그(teamplemate.demo.enabled=true)가 켜졌을 때만 빈이 된다.
 *
 * 왜 필요한가: FE는 room.isDemo를 보고 데모 버튼을 보인다. 플래그를 켜기 전에 만든 방도 시연에서 쓰려면 is_demo가
 * true여야 한다. 새 방은 RoomCreationService가 이미 데모로 만들므로 기존 방만 대상이다.
 * 누가 부르나: Spring Boot가 기동 완료 직전에 호출한다(ApplicationRunner). 무엇을 부르나: DemoClockPort.markAllDemo.
 * 운영에서는 플래그가 꺼져 있어 이 빈이 없다.
 */
package com.teamplemate.agentrun.service;

import com.teamplemate.shared.port.DemoClockPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "teamplemate.demo.enabled", havingValue = "true")
public class DemoRoomsInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DemoRoomsInitializer.class);

    private final DemoClockPort demoClock;

    public DemoRoomsInitializer(DemoClockPort demoClock) {
        this.demoClock = demoClock;
    }

    @Override
    public void run(ApplicationArguments args) {
        log.info("데모 플래그 ON: 일반 방 {}개를 데모 방으로 전환했습니다.", demoClock.markAllDemo());
    }
}
