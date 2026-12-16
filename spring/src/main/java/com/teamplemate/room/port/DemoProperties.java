/*
 * 데모 기능 플래그(teamplemate.demo.enabled, 환경변수 TEAMPLEMATE_DEMO_ENABLED). 기본 false(운영 feature flag, API A089).
 *
 * 누가 쓰나: DemoClockAdapter(켜져 있으면 모든 방을 데모 방으로 취급). 컨트롤러·이니셜라이저는 같은 키를
 * @ConditionalOnProperty로 읽어 빈 자체를 만들지 않는다.
 */
package com.teamplemate.room.port;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("teamplemate.demo")
public record DemoProperties(boolean enabled) {
}
