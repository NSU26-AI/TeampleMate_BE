package com.teamplemate.shared.security;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import com.teamplemate.shared.error.ApiErrors;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.SecurityContextHolderFilter;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.web.filter.CorsFilter;
import org.springframework.web.cors.*;

@Configuration
@EnableConfigurationProperties(AuthProperties.class)
public class SecurityConfig {
    // 내부 API는 기존 서비스 토큰 필터가 인증한다. 외부 access JWT 체인과 분리한다.
    @Bean
    @org.springframework.core.annotation.Order(1)
    SecurityFilterChain internalFilterChain(HttpSecurity http) throws Exception {
        return http.securityMatcher("/internal/v1/**")
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .csrf(c -> c.disable()).requestCache(c -> c.disable())
                .authorizeHttpRequests(a -> a.anyRequest().permitAll())
                .build();
    }
    @Bean Clock clock() { return Clock.systemUTC(); }
    @Bean JwtEncoder jwtEncoder(AuthProperties properties) {
        return new NimbusJwtEncoder(new ImmutableSecret<>(properties.jwtSecret().getBytes(StandardCharsets.UTF_8)));
    }
    @Bean JwtDecoder jwtDecoder(AuthProperties properties, Clock clock) {
        var key = new SecretKeySpec(properties.jwtSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        var decoder = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
        var timestamps = new JwtTimestampValidator(Duration.ZERO);
        timestamps.setClock(clock);
        OAuth2TokenValidator<Jwt> claims = jwt -> {
            try {
                if (jwt.getExpiresAt() != null && jwt.getExpiresAt().isAfter(clock.instant()) && jwt.getSubject() != null && jwt.getSubject().matches("[1-9][0-9]*")
                        && Long.parseLong(jwt.getSubject()) > 0 && "access".equals(jwt.getClaimAsString("token_use"))) {
                    return OAuth2TokenValidatorResult.success();
                }
            } catch (RuntimeException ignored) { }
            return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token"));
        };
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(timestamps, new JwtIssuerValidator(properties.issuer()), claims));
        return decoder;
    }
    @Bean CorsConfigurationSource corsConfigurationSource(AuthProperties properties) {
        var config = new CorsConfiguration();
        config.setAllowedOrigins(List.of(properties.frontendOrigin().toString()));
        config.setAllowedMethods(List.of("GET", "HEAD", "POST", "PATCH", "PUT", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("Authorization", "Content-Type", "X-CSRF-Token", "Idempotency-Key"));
        config.setExposedHeaders(List.of("X-Request-Id", "Content-Disposition"));
        config.setAllowCredentials(true);
        var source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", config);
        return source;
    }
    @Bean
    @org.springframework.core.annotation.Order(2)
    SecurityFilterChain securityFilterChain(HttpSecurity http, JwtDecoder decoder,
            @org.springframework.beans.factory.annotation.Qualifier("corsConfigurationSource") CorsConfigurationSource cors, ApiErrors errors) throws Exception {
        var corsFilter = new CorsFilter(cors);
        var processor = new DefaultCorsProcessor();
        corsFilter.setCorsProcessor((config, req, res) -> {
            if (CorsUtils.isCorsRequest(req) && config != null) {
                var method = CorsUtils.isPreFlightRequest(req)
                        ? HttpMethod.valueOf(req.getHeader("Access-Control-Request-Method")) : HttpMethod.valueOf(req.getMethod());
                var headers = new org.springframework.http.server.ServletServerHttpRequest(req).getHeaders();
                var requestedHeaders = CorsUtils.isPreFlightRequest(req)
                        ? headers.getAccessControlRequestHeaders() : new java.util.ArrayList<>(headers.headerNames());
                if (config.checkOrigin(req.getHeader("Origin")) == null || config.checkHttpMethod(method) == null
                        || (CorsUtils.isPreFlightRequest(req) && config.checkHeaders(requestedHeaders) == null)) {
                    errors.write(req, res, HttpStatus.FORBIDDEN, "FORBIDDEN", "허용되지 않은 요청입니다.");
                    return false;
                }
            }
            return processor.processRequest(config, req, res);
        });
        return http.securityMatcher("/api/**").sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(c -> c.disable())
                // 쿠키 기반 변경 API는 AuthSessionService에서 세션 바인딩 CSRF와 Origin을 함께 검증한다.
                .csrf(c -> c.disable()).cors(c -> c.disable())
                .addFilterBefore(corsFilter, CsrfFilter.class)
                .formLogin(c -> c.disable()).httpBasic(c -> c.disable()).logout(c -> c.disable())
                .addFilterBefore(new RequestIdFilter(), SecurityContextHolderFilter.class)
                .authorizeHttpRequests(a -> a
                        .requestMatchers(HttpMethod.GET, "/api/v1/auth/kakao/authorize", "/api/v1/auth/kakao/callback", "/api/v1/auth/csrf").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/refresh", "/api/v1/auth/logout").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/invites/*").permitAll()
                        .requestMatchers(HttpMethod.GET, "/api/v1/users/me").authenticated()
                        .anyRequest().authenticated())
                .exceptionHandling(e -> e
                        .authenticationEntryPoint((req, res, ex) -> errors.write(req, res, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "다시 로그인해 주세요."))
                        .accessDeniedHandler((req, res, ex) -> errors.write(req, res, HttpStatus.FORBIDDEN, "FORBIDDEN", "허용되지 않은 요청입니다.")))
                .oauth2ResourceServer(o -> o.bearerTokenResolver(request -> InviteTokenMaskingFilter.isPreview(request) ? null
                                : new org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver().resolve(request))
                        .jwt(j -> j.decoder(decoder))
                        .authenticationEntryPoint((req, res, ex) -> errors.write(req, res, HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "다시 로그인해 주세요.")))
                .build();
    }
}
