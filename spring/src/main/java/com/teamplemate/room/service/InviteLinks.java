package com.teamplemate.room.service;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.security.AuthProperties;
import com.teamplemate.shared.security.TokenSecrets;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class InviteLinks {
    private final String secret;
    private final AuthProperties auth;

    public InviteLinks(@Value("${room.invite-token-secret:}") String secret, AuthProperties auth) {
        this.secret = secret;
        this.auth = auth;
    }

    public void requireConfigured() {
        if (secret == null || secret.isBlank() || secret.getBytes(StandardCharsets.UTF_8).length < 32
                || secret.equals(auth.jwtSecret()) || secret.equals(auth.stateSecret()) || secret.equals(auth.csrfSecret())) {
            throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
    }

    public String token(long roomId, long memberId, String key, Instant expiresAt) {
        requireConfigured();
        return TokenSecrets.sign(secret, "room-invite:v1\n" + roomId + "\n" + memberId + "\n" + expiresAt + "\n" + key);
    }

    public String urlPrefix() { return auth.frontendOrigin() + "/invites/"; }
}
