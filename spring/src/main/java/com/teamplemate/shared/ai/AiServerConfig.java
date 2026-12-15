/*
 * AI 서버를 부르는 RestClient를 만든다. complaint의 분류 어댑터처럼 AI를 부르는 어댑터가 주입받는다.
 * 에이전트 실행(HttpAgentRunnerAdapter)은 읽기 제한이 긴 aiRunRestClient, 회의 전사는 aiMeetingRestClient를 쓰고, 나머지는 aiRestClient를 쓴다.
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

    // 실행 한 번은 모델 호출과 도구 호출을 여러 번 잇는다. 검토를 3번 거치는 고충 실행은 90초를 넘긴다
    private static final Duration RUN_READ_TIMEOUT = Duration.ofSeconds(300);

    // 회의 녹음은 수십 분짜리라 변환과 전사에 몇 분이 걸린다
    private static final Duration MEETING_READ_TIMEOUT = Duration.ofMinutes(15);

    /** 짧은 AI 호출(분류, 검토 등)용. 빈 이름이 메서드 이름이라, 파라미터 이름이 aiRestClient인 곳에 주입된다. */
    @Bean
    RestClient aiRestClient(AiServerProperties properties) {
        return client(properties, READ_TIMEOUT);
    }

    /** 회의 녹음 전사용. 변환과 STT가 길어 읽기 제한이 15분이다. @Qualifier("aiMeetingRestClient")로 받는다. */
    @Bean
    RestClient aiMeetingRestClient(AiServerProperties properties) {
        return client(properties, MEETING_READ_TIMEOUT);
    }

    /** 에이전트 실행·재개용. 읽기 제한만 다르다. @Qualifier("aiRunRestClient")로 받는다. */
    @Bean
    RestClient aiRunRestClient(AiServerProperties properties) {
        return client(properties, RUN_READ_TIMEOUT);
    }

    // 두 빈이 읽기 제한 말고는 같은 설정을 쓰도록 한 곳에서 만든다
    private static RestClient client(AiServerProperties properties, Duration readTimeout) {
        // HTTP/1.1로 고정한다. JDK 기본값(HTTP/2)은 평문 연결에서 업그레이드 헤더를 붙이는데,
        // AI 서버(uvicorn)는 이를 지원하지 않아 요청 본문을 읽지 못할 수 있다
        HttpClient http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(readTimeout);
        return RestClient.builder()
                .requestFactory(factory)
                .baseUrl(properties.baseUrl())
                .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + properties.serviceToken())
                .build();
    }
}
