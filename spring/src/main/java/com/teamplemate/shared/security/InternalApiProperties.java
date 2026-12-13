/*
 * 내부 API(/internal/v1) 인증 설정. application.properties의 teamplemate.internal.* 를 받는다.
 * InternalSecurityConfig가 읽어 InternalServiceTokenFilter에 넘긴다.
 */
package com.teamplemate.shared.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param serviceToken AI 서버가 자신을 증명하는 토큰(환경변수 SPRING_SERVICE_TOKEN).
 *                     없거나 비어 있으면 내부 API는 모든 요청을 거절한다
 */
@ConfigurationProperties("teamplemate.internal")
public record InternalApiProperties(String serviceToken) {

    // record의 기본 toString은 값을 그대로 찍는다. 토큰이 로그에 남지 않게 바꾼다(spring.md 보안)
    @Override
    public String toString() {
        return "InternalApiProperties[serviceToken=(숨김)]";
    }
}
