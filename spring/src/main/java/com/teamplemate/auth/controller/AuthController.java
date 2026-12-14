package com.teamplemate.auth.controller;

import com.teamplemate.auth.dto.TokenResponse;
import com.teamplemate.auth.port.KakaoPort;
import com.teamplemate.auth.service.AuthSessionService;
import com.teamplemate.auth.service.OAuthStateService;
import com.teamplemate.shared.error.AuthException;
import com.teamplemate.shared.security.AuthCookies;
import com.teamplemate.shared.security.AuthProperties;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {
    public record LoginUrl(String authorizeUrl) {}
    public record Csrf(String csrfToken) {}
    private final OAuthStateService states;
    private final KakaoPort kakao;
    private final AuthSessionService sessions;
    private final AuthCookies cookies;
    private final AuthProperties properties;
    public AuthController(OAuthStateService states, KakaoPort kakao, AuthSessionService sessions,
                          AuthCookies cookies, AuthProperties properties) {
        this.states = states; this.kakao = kakao; this.sessions = sessions; this.cookies = cookies; this.properties = properties;
    }
    @GetMapping("/kakao/authorize")
    public ResponseEntity<LoginUrl> authorize() {
        var state = states.create();
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, cookies.state(state.cookie()).toString())
                .body(new LoginUrl(kakao.authorizeUrl(state.query())));
    }
    @GetMapping("/kakao/callback")
    public ResponseEntity<Void> callback(@RequestParam(required = false) String code,
            @RequestParam(required = false) String state, @RequestParam(required = false) String error,
            HttpServletRequest request, HttpServletResponse response) {
        response.addHeader(HttpHeaders.SET_COOKIE, cookies.clearState().toString());
        states.verify(state, cookie(request, cookies.stateName()));
        if (error != null) throw new AuthException(HttpStatus.BAD_REQUEST, "KAKAO_LOGIN_CANCELLED", "카카오 로그인이 취소되었습니다.");
        var identity = kakao.exchange(code);
        String refresh = sessions.login(identity.subject(), identity.nickname());
        return ResponseEntity.status(HttpStatus.SEE_OTHER).location(properties.frontendLoginSuccessUri())
                .header(HttpHeaders.SET_COOKIE, cookies.clearState().toString(), cookies.refresh(refresh).toString()).build();
    }
    @GetMapping("/csrf")
    public Csrf csrf(HttpServletRequest request, @RequestHeader(value = "Origin", required = false) String origin) {
        return new Csrf(sessions.csrf(cookie(request, cookies.refreshName()), csrfOrigin(request, origin)));
    }
    @PostMapping("/refresh")
    public ResponseEntity<TokenResponse> refresh(HttpServletRequest request,
            @RequestHeader(value = "Origin", required = false) String origin,
            @RequestHeader(value = "X-CSRF-Token", required = false) String csrf) {
        var result = sessions.refresh(cookie(request, cookies.refreshName()), csrf, origin);
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, cookies.refresh(result.refreshToken()).toString()).body(result.token());
    }
    @PostMapping("/logout")
    public ResponseEntity<Void> logout(HttpServletRequest request,
            @RequestHeader(value = "Origin", required = false) String origin,
            @RequestHeader(value = "X-CSRF-Token", required = false) String csrf) {
        sessions.logout(cookie(request, cookies.refreshName()), csrf, origin);
        return ResponseEntity.noContent().header(HttpHeaders.SET_COOKIE, cookies.clearRefresh().toString()).build();
    }
    private String csrfOrigin(HttpServletRequest request, String origin) {
        if (origin != null) return origin;
        // 동일 Origin GET은 브라우저가 Origin 헤더를 생략할 수 있다.
        if ("same-origin".equals(request.getHeader("Sec-Fetch-Site"))) return properties.frontendOrigin().toString();
        String referer = request.getHeader("Referer");
        if (referer != null) {
            try {
                var uri = java.net.URI.create(referer);
                if (uri.getUserInfo() == null && uri.getHost() != null) return uri.getScheme() + "://" + uri.getRawAuthority();
            } catch (IllegalArgumentException ignored) { }
        }
        return null;
    }
    private String cookie(HttpServletRequest request, String name) {
        String found = null;
        if (request.getCookies() != null) for (Cookie cookie : request.getCookies()) {
            if (cookie.getName().equals(name)) {
                if (found != null) throw AuthException.unauthorized();
                found = cookie.getValue();
            }
        }
        return found;
    }
}
