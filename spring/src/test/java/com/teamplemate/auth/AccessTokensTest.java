package com.teamplemate.auth;

import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.shared.security.SecurityConfig;
import java.time.*;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import static org.assertj.core.api.Assertions.*;

class AccessTokensTest {
    private final Instant now = Instant.parse("2026-12-14T00:00:00Z");
    private final Clock clock = Clock.fixed(now, ZoneOffset.UTC);
    private final com.teamplemate.shared.security.AuthProperties props = AuthTestProperties.properties();
    // Same production bean factories are accessed via a Spring configuration instance in SecurityTokenTestSupport.
    @Test void issuedJwtCanBeVerifiedAndUsesStringSubject() {
        var beans = new com.teamplemate.shared.security.SecurityTokenTestSupport();
        var token = new AccessTokens(beans.encoder(props), props, clock).issue(9007199254740993L);
        var jwt = beans.decoder(props, clock).decode(token.accessToken());
        assertThat(jwt.getSubject()).isEqualTo("9007199254740993");
        assertThat(jwt.getClaimAsString("iss")).isEqualTo("teamplemate");
        assertThat(jwt.getExpiresAt()).isEqualTo(now.plusSeconds(900));
        assertThat(token.expiresIn()).isEqualTo(900);
        assertThat(token.tokenType()).isEqualTo("Bearer");
    }
    @Test void rejectsExpiredTamperedAndWrongIssuerTokens() {
        var beans = new com.teamplemate.shared.security.SecurityTokenTestSupport();
        var encoder = beans.encoder(props);
        var decoder = beans.decoder(props, clock);
        var expired = new AccessTokens(encoder, props, Clock.fixed(now.minusSeconds(900), ZoneOffset.UTC)).issue(1);
        assertThatThrownBy(() -> decoder.decode(expired.accessToken())).isInstanceOf(JwtException.class);
        var token = new AccessTokens(encoder, props, clock).issue(1).accessToken();
        assertThatThrownBy(() -> decoder.decode(token.substring(0, token.lastIndexOf('.') + 1) + "A".repeat(43))).isInstanceOf(JwtException.class);
        var wrong = JwtClaimsSet.builder().issuer("wrong").subject("1").issuedAt(now).expiresAt(now.plusSeconds(60)).claim("token_use", "access").build();
        String wrongToken = encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), wrong)).getTokenValue();
        assertThatThrownBy(() -> decoder.decode(wrongToken)).isInstanceOf(JwtException.class);
    }
    @Test void rejectsMissingExpirationAndInvalidSubject() {
        var beans = new com.teamplemate.shared.security.SecurityTokenTestSupport();
        for (String subject : new String[]{"0", "-1", "1x", "999999999999999999999999999"}) {
            var claims = JwtClaimsSet.builder().issuer(props.issuer()).subject(subject).issuedAt(now)
                    .expiresAt(now.plusSeconds(60)).claim("token_use", "access").build();
            String token = beans.encoder(props).encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
            assertThatThrownBy(() -> beans.decoder(props, clock).decode(token)).isInstanceOf(JwtException.class);
        }
        var claims = JwtClaimsSet.builder().issuer(props.issuer()).subject("1").issuedAt(now).claim("token_use", "access").build();
        String token = beans.encoder(props).encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
        assertThatThrownBy(() -> beans.decoder(props, clock).decode(token)).isInstanceOf(JwtException.class);
    }
}
