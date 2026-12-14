package com.teamplemate.auth;

import com.teamplemate.shared.security.AuthProperties;
import java.net.URI;
import java.time.Duration;

public final class AuthTestProperties {
    private AuthTestProperties() {}
    public static AuthProperties properties() {
        return new AuthProperties("test-client", "test-client-secret",
                URI.create("https://api.example.test/api/v1/auth/kakao/callback"),
                URI.create("https://app.example.test"), URI.create("https://app.example.test/login/complete"),
                "jwt-test-key-at-least-32-bytes-long-0001", "state-test-key-at-least-32-bytes-long-002",
                "csrf-test-key-at-least-32-bytes-long-0003", "teamplemate",
                Duration.ofMinutes(15), Duration.ofDays(14), Duration.ofMinutes(5), true, "Lax");
    }
}
