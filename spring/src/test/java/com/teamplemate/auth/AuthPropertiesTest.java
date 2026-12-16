package com.teamplemate.auth;

import com.teamplemate.shared.security.AuthCookies;
import com.teamplemate.shared.security.AuthProperties;
import java.net.URI;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class AuthPropertiesTest {
    private AuthProperties config(boolean secure, String redirect, String origin, String success, String key, String sameSite) {
        var p = AuthTestProperties.properties();
        return new AuthProperties(p.kakaoClientId(), p.kakaoClientSecret(), URI.create(redirect), URI.create(origin),
                URI.create(success), key, p.stateSecret(), p.csrfSecret(), p.issuer(), p.accessTtl(), p.refreshTtl(),
                p.stateTtl(), secure, sameSite);
    }
    @Test void acceptsFrontendHashRouteForLoginRedirect() {
        var p = AuthTestProperties.properties();
        assertThat(config(true, p.kakaoRedirectUri().toString(), p.frontendOrigin().toString(),
                "https://app.example.test/#/login", p.jwtSecret(), "Lax")
                .frontendLoginSuccessUri().getFragment()).isEqualTo("/login");
    }
    @Test void localHttpRequiresExplicitSecureOffAndLoopbackUrls() {
        var p = config(false, "http://localhost:8080/api/v1/auth/kakao/callback", "http://localhost:5173",
                "http://localhost:5173/login/complete", AuthTestProperties.properties().jwtSecret(), "Lax");
        var cookies = new AuthCookies(p);
        assertThat(cookies.refreshName()).isEqualTo("tm_refresh");
        assertThat(cookies.refresh("test").isSecure()).isFalse();
        assertThatThrownBy(() -> config(false, "http://api.example.test/callback", "http://localhost:5173",
                "http://localhost:5173/login/complete", p.jwtSecret(), "Lax")).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void rejectsWeakKeysRedirectMismatchAndInsecureProduction() {
        var p = AuthTestProperties.properties();
        assertThatThrownBy(() -> config(true, p.kakaoRedirectUri().toString(), p.frontendOrigin().toString(),
                p.frontendLoginSuccessUri().toString(), "short", "Lax")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> config(true, p.kakaoRedirectUri().toString(), p.frontendOrigin().toString(),
                "https://evil.test/complete", p.jwtSecret(), "Lax")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> config(true, "http://api.example.test/callback", p.frontendOrigin().toString(),
                p.frontendLoginSuccessUri().toString(), p.jwtSecret(), "Lax")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> config(true, p.kakaoRedirectUri().toString(), "https://app.example.test/",
                p.frontendLoginSuccessUri().toString(), p.jwtSecret(), "Lax")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> config(true, p.kakaoRedirectUri().toString(), p.frontendOrigin().toString(),
                p.frontendLoginSuccessUri().toString(), p.stateSecret(), "Lax")).isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining(p.stateSecret());
    }
    @Test void productionCookiesAreHostOnlyHttpOnlyAndSecure() {
        var cookies = new AuthCookies(AuthTestProperties.properties());
        var cookie = cookies.refresh("test");
        assertThat(cookie.getName()).startsWith("__Host-");
        assertThat(cookie.getDomain()).isNull();
        assertThat(cookie.getPath()).isEqualTo("/");
        assertThat(cookie.isHttpOnly()).isTrue();
        assertThat(cookie.isSecure()).isTrue();
        assertThat(cookies.clearRefresh().getName()).isEqualTo(cookie.getName());
        assertThat(cookies.clearRefresh().getMaxAge()).isZero();
        assertThat(AuthTestProperties.properties().toString()).doesNotContain(AuthTestProperties.properties().jwtSecret());
    }
}
