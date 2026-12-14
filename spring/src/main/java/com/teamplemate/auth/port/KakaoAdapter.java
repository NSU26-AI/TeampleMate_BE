package com.teamplemate.auth.port;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.teamplemate.shared.error.AuthException;
import com.teamplemate.shared.security.AuthProperties;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;

@Component
public class KakaoAdapter implements KakaoPort {
    private final AuthProperties properties;
    private final RestClient client;
    @org.springframework.beans.factory.annotation.Autowired
    public KakaoAdapter(AuthProperties properties) {
        this(properties, createClient());
    }
    public KakaoAdapter(AuthProperties properties, RestClient client) { this.properties = properties; this.client = client; }
    private static RestClient createClient() {
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(Duration.ofSeconds(5));
        return RestClient.builder().requestFactory(factory).build();
    }
    @Override public String authorizeUrl(String state) {
        return UriComponentsBuilder.fromUriString("https://kauth.kakao.com/oauth/authorize")
                .queryParam("response_type", "code").queryParam("client_id", properties.kakaoClientId())
                .queryParam("redirect_uri", properties.kakaoRedirectUri()).queryParam("state", state)
                .build().encode().toUriString();
    }
    @Override public Identity exchange(String code) {
        if (code == null || code.isBlank() || code.length() > 2048) {
            throw new AuthException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "인가 코드가 필요합니다.");
        }
        var form = new LinkedMultiValueMap<String, String>();
        form.add("grant_type", "authorization_code");
        form.add("client_id", properties.kakaoClientId());
        form.add("redirect_uri", properties.kakaoRedirectUri().toString());
        form.add("code", code);
        if (properties.kakaoClientSecret() != null && !properties.kakaoClientSecret().isBlank()) {
            form.add("client_secret", properties.kakaoClientSecret());
        }
        try {
            var token = client.post().uri("https://kauth.kakao.com/oauth/token").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form).retrieve().body(KakaoToken.class);
            if (token == null || token.accessToken() == null || token.accessToken().isBlank()) throw unavailable();
            var user = client.get().uri("https://kapi.kakao.com/v2/user/me")
                    .headers(h -> h.setBearerAuth(token.accessToken())).retrieve().body(KakaoUser.class);
            if (user == null || user.id() == null || user.id() <= 0) throw unavailable();
            String nickname = user.account() == null || user.account().profile() == null ? null : user.account().profile().nickname();
            return new Identity(user.id().toString(), nickname);
        } catch (RestClientException | IllegalArgumentException e) {
            // 카카오의 오류 응답 원문에는 인증 정보가 포함될 수 있다.
            throw unavailable();
        }
    }
    private AuthException unavailable() { return new AuthException(HttpStatus.BAD_GATEWAY, "KAKAO_LOGIN_FAILED", "카카오 로그인을 완료하지 못했습니다. 다시 시도해 주세요."); }
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record KakaoToken(@JsonProperty("access_token") String accessToken) {
        @Override public String toString() { return "KakaoToken[redacted]"; }
    }
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record KakaoUser(Long id, @JsonProperty("kakao_account") Account account) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Account(Profile profile) {}
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Profile(String nickname) {}
}
