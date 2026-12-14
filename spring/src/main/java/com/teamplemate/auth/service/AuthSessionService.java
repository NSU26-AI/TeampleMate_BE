package com.teamplemate.auth.service;

import com.teamplemate.auth.dto.TokenResponse;
import com.teamplemate.auth.entity.AuthSession;
import com.teamplemate.auth.port.AuthUserPort;
import com.teamplemate.auth.repository.AuthSessionRepository;
import com.teamplemate.shared.error.AuthException;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.shared.security.AuthProperties;
import com.teamplemate.shared.security.TokenSecrets;
import java.time.Clock;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AuthSessionService {
    public record Rotation(String refreshToken, TokenResponse token) {
        @Override public String toString() { return "Rotation[redacted]"; }
    }
    private final AuthSessionRepository sessions;
    private final AuthUserPort users;
    private final AccessTokens accessTokens;
    private final AuthProperties properties;
    private final Clock clock;
    public AuthSessionService(AuthSessionRepository sessions, AuthUserPort users, AccessTokens accessTokens,
                              AuthProperties properties, Clock clock) {
        this.sessions = sessions; this.users = users; this.accessTokens = accessTokens;
        this.properties = properties; this.clock = clock;
    }
    @Transactional
    public String login(String subject, String nickname) {
        return create(users.signIn(subject, nickname));
    }
    @Transactional(readOnly = true)
    public String csrf(String refreshToken, String origin) {
        requireOrigin(origin);
        var session = find(refreshToken, false);
        users.requireActive(session.userId());
        return csrfValue(refreshToken);
    }
    @Transactional
    public Rotation refresh(String refreshToken, String csrfToken, String origin) {
        verifyRequest(refreshToken, csrfToken, origin);
        var session = find(refreshToken, true);
        users.requireActive(session.userId());
        session.revoke(clock.instant());
        String next = create(session.userId());
        return new Rotation(next, accessTokens.issue(session.userId()));
    }
    @Transactional
    public void logout(String refreshToken, String csrfToken, String origin) {
        verifyRequest(refreshToken, csrfToken, origin);
        find(refreshToken, true).revoke(clock.instant());
    }
    private String create(long userId) {
        String token = TokenSecrets.random();
        var now = clock.instant();
        sessions.save(new AuthSession(userId, TokenSecrets.hash(token), now, now.plus(properties.refreshTtl())));
        return token;
    }
    private AuthSession find(String token, boolean lock) {
        if (!TokenSecrets.valid(token)) throw AuthException.unauthorized();
        String hash = TokenSecrets.hash(token);
        var session = (lock ? sessions.lockByHash(hash) : sessions.findByRefreshTokenHash(hash)).orElseThrow(AuthException::unauthorized);
        if (!session.activeAt(clock.instant())) throw AuthException.unauthorized();
        return session;
    }
    private void requireOrigin(String origin) {
        if (!properties.frontendOrigin().toString().equals(origin)) throw AuthException.forbidden();
    }
    private String csrfValue(String token) { return TokenSecrets.sign(properties.csrfSecret(), "csrf:" + TokenSecrets.hash(token)); }
    private void verifyRequest(String token, String csrf, String origin) {
        requireOrigin(origin);
        if (!TokenSecrets.valid(token)) throw AuthException.unauthorized();
        if (!TokenSecrets.equal(csrfValue(token), csrf)) throw AuthException.forbidden();
    }
}
