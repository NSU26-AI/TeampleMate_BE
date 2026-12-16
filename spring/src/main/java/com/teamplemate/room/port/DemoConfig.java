/* DemoProperties를 설정 바인딩 대상으로 등록한다(@ConfigurationPropertiesScan을 쓰지 않는 프로젝트라 명시한다). */
package com.teamplemate.room.port;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DemoProperties.class)
public class DemoConfig {
}
