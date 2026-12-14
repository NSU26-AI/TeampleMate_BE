/*
 * AI 서버(ai/) 연결 설정. application.properties의 teamplemate.ai.* 를 받는다.
 * AiServerConfig가 읽어 RestClient를 만든다.
 */
package com.teamplemate.shared.ai;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param baseUrl      AI 서버 주소(환경변수 AI_BASE_URL)
 * @param serviceToken Spring이 자신을 증명하는 토큰(환경변수 SPRING_SERVICE_TOKEN). 내부 API와 같은 값을 쓴다
 */
@ConfigurationProperties("teamplemate.ai")
public record AiServerProperties(String baseUrl, String serviceToken) {

    // record의 기본 toString은 값을 그대로 찍는다. 토큰이 로그에 남지 않게 바꾼다(spring.md 보안)
    @Override
    public String toString() {
        return "AiServerProperties[baseUrl=" + baseUrl + ", serviceToken=(숨김)]";
    }
}
