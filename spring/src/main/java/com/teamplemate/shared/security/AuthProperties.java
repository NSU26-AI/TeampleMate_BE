package com.teamplemate.shared.security;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("auth")
public record AuthProperties(String kakaoClientId, String kakaoClientSecret, URI kakaoRedirectUri,
        URI frontendOrigin, URI frontendLoginSuccessUri, String jwtSecret, String stateSecret,
        String csrfSecret, String issuer, Duration accessTtl, Duration refreshTtl, Duration stateTtl,
        boolean cookieSecure, String cookieSameSite) {
    public AuthProperties {
        if (kakaoClientId == null || kakaoClientId.isBlank() || issuer == null || issuer.isBlank()) {
            throw new IllegalArgumentException("카카오 client ID와 JWT issuer가 필요합니다.");
        }
        for (String key : new String[]{jwtSecret, stateSecret, csrfSecret}) {
            if (key == null || key.getBytes(StandardCharsets.UTF_8).length < 32) {
                throw new IllegalArgumentException("인증 서명 키는 각각 최소 32바이트가 필요합니다.");
            }
        }
        if (jwtSecret.equals(stateSecret) || jwtSecret.equals(csrfSecret) || stateSecret.equals(csrfSecret)) {
            throw new IllegalArgumentException("인증 서명 키는 용도별로 달라야 합니다.");
        }
        for (Duration ttl : new Duration[]{accessTtl, refreshTtl, stateTtl}) {
            if (ttl == null || ttl.getSeconds() < 1) throw new IllegalArgumentException("토큰 수명은 1초 이상이어야 합니다.");
        }
        for (URI uri : new URI[]{kakaoRedirectUri, frontendOrigin, frontendLoginSuccessUri}) {
            if (uri == null || uri.getHost() == null || uri.getUserInfo() != null
                    || !("https".equals(uri.getScheme()) || "http".equals(uri.getScheme()))) {
                throw new IllegalArgumentException("인증 URL 설정을 확인해 주세요.");
            }
            if (cookieSecure && !"https".equals(uri.getScheme())) {
                throw new IllegalArgumentException("운영 인증 URL은 HTTPS여야 합니다.");
            }
            if (!cookieSecure && !Set.of("localhost", "127.0.0.1", "[::1]").contains(uri.getHost())) {
                throw new IllegalArgumentException("Secure 쿠키 해제는 localhost에서만 허용합니다.");
            }
        }
        if ((frontendOrigin.getPath() != null && !frontendOrigin.getPath().isEmpty())
                || frontendOrigin.getQuery() != null || frontendOrigin.getFragment() != null
                || kakaoRedirectUri.getQuery() != null || kakaoRedirectUri.getFragment() != null
                || !origin(frontendLoginSuccessUri).equals(frontendOrigin.toString())) {
            throw new IllegalArgumentException("프론트 Origin과 리다이렉트 설정을 확인해 주세요.");
        }
        if (cookieSameSite == null || !Set.of("Lax", "Strict", "None").contains(cookieSameSite) || (!cookieSecure && "None".equals(cookieSameSite))) {
            throw new IllegalArgumentException("쿠키 SameSite 설정을 확인해 주세요.");
        }
    }
    private static String origin(URI uri) { return uri.getScheme() + "://" + uri.getRawAuthority(); }
    @Override public String toString() { return "AuthProperties[redacted]"; }
}
