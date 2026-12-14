/*
 * AI 서버를 부르는 RestClient를 만든다. complaint의 분류 어댑터처럼 AI를 부르는 어댑터가 주입받는다.
 * 주소, 서비스 토큰, 제한 시간을 여기 한 곳에서 정한다.
 */
package com.teamplemate.shared.ai;

import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AiServerProperties.class)
public class AiServerConfig {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    // AI 서버는 모델 호출을 30초씩 최대 두 번(형식 오류 재시도) 하므로 그보다 길게 기다린다
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(90);

    @Bean
    RestClient aiRestClient(AiServerProperties properties) {
        // HTTP/1.1로 고정한다. JDK 기본값(HTTP/2)은 평문 연결에서 업그레이드 헤더를 붙이는데,
        // AI 서버(uvicorn)는 이를 지원하지 않아 요청 본문을 읽지 못할 수 있다
        HttpClient http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(READ_TIMEOUT);
        return RestClient.builder()
                .requestFactory(factory)
                .baseUrl(properties.baseUrl())
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + properties.serviceToken())
                .build();
    }
}
