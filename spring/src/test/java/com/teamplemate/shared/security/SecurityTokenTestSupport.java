package com.teamplemate.shared.security;

import java.time.Clock;
import org.springframework.security.oauth2.jwt.*;

public class SecurityTokenTestSupport {
    public JwtEncoder encoder(AuthProperties properties) { return new SecurityConfig().jwtEncoder(properties); }
    public JwtDecoder decoder(AuthProperties properties, Clock clock) { return new SecurityConfig().jwtDecoder(properties, clock); }
}
