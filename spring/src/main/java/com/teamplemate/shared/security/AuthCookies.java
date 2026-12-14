package com.teamplemate.shared.security;

import java.time.Duration;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

@Component
public class AuthCookies {
    private final AuthProperties properties;
    public AuthCookies(AuthProperties properties) { this.properties = properties; }
    public String stateName() { return prefix() + "tm_state"; }
    public String refreshName() { return prefix() + "tm_refresh"; }
    private String prefix() { return properties.cookieSecure() ? "__Host-" : ""; }
    public ResponseCookie state(String value) { return cookie(stateName(), value, properties.stateTtl(), "Lax"); }
    public ResponseCookie clearState() { return cookie(stateName(), "", Duration.ZERO, "Lax"); }
    public ResponseCookie refresh(String value) { return cookie(refreshName(), value, properties.refreshTtl(), properties.cookieSameSite()); }
    public ResponseCookie clearRefresh() { return cookie(refreshName(), "", Duration.ZERO, properties.cookieSameSite()); }
    private ResponseCookie cookie(String name, String value, Duration ttl, String sameSite) {
        return ResponseCookie.from(name, value).httpOnly(true).secure(properties.cookieSecure())
                .path("/").sameSite(sameSite).maxAge(ttl).build();
    }
}
