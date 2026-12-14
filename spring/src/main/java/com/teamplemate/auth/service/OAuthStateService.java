package com.teamplemate.auth.service;

import com.teamplemate.shared.error.AuthException;
import com.teamplemate.shared.security.AuthProperties;
import com.teamplemate.shared.security.TokenSecrets;
import java.time.Clock;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class OAuthStateService {
    public record State(String query, String cookie) {}
    private final AuthProperties properties;
    private final Clock clock;
    public OAuthStateService(AuthProperties properties, Clock clock) { this.properties = properties; this.clock = clock; }
    public State create() {
        String nonce = TokenSecrets.random();
        String body = nonce + "." + clock.instant().plus(properties.stateTtl()).getEpochSecond();
        return new State(nonce, body + "." + TokenSecrets.sign(properties.stateSecret(), body));
    }
    public void verify(String query, String cookie) {
        if (!TokenSecrets.valid(query) || cookie == null || cookie.length() > 200) throw invalid();
        String[] parts = cookie.split("[.]", -1);
        if (parts.length != 3 || !TokenSecrets.equal(query, parts[0])
                || !TokenSecrets.equal(TokenSecrets.sign(properties.stateSecret(), parts[0] + "." + parts[1]), parts[2])) throw invalid();
        try {
            long expires = Long.parseLong(parts[1]);
            long now = clock.instant().getEpochSecond();
            if (expires <= now || expires > now + properties.stateTtl().getSeconds()) throw invalid();
        } catch (NumberFormatException e) { throw invalid(); }
    }
    private AuthException invalid() { return new AuthException(HttpStatus.BAD_REQUEST, "INVALID_OAUTH_STATE", "로그인을 다시 시작해 주세요."); }
}
