package com.teamplemate.shared.security;

import com.teamplemate.auth.dto.TokenResponse;
import java.time.Clock;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Component;

@Component
public class AccessTokens {
    private final JwtEncoder encoder;
    private final AuthProperties properties;
    private final Clock clock;
    public AccessTokens(JwtEncoder encoder, AuthProperties properties, Clock clock) {
        this.encoder = encoder; this.properties = properties; this.clock = clock;
    }
    public TokenResponse issue(long userId) {
        var now = clock.instant();
        var claims = JwtClaimsSet.builder().issuer(properties.issuer()).subject(Long.toString(userId))
                .issuedAt(now).expiresAt(now.plus(properties.accessTtl())).claim("token_use", "access").build();
        var header = JwsHeader.with(MacAlgorithm.HS256).build();
        return new TokenResponse(encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue(),
                "Bearer", properties.accessTtl().getSeconds());
    }
}
