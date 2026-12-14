package com.teamplemate.auth;

import com.teamplemate.auth.port.KakaoAdapter;
import com.teamplemate.shared.error.AuthException;
import java.io.IOException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.*;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class KakaoAdapterTest {
    private MockRestServiceServer server;
    private KakaoAdapter adapter;
    @BeforeEach void setup() {
        var builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        adapter = new KakaoAdapter(AuthTestProperties.properties(), builder.build());
    }
    private void token(String response) {
        server.expect(requestTo("https://kauth.kakao.com/oauth/token"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().contentType(MediaType.APPLICATION_FORM_URLENCODED))
                .andExpect(content().string(org.hamcrest.Matchers.allOf(
                        org.hamcrest.Matchers.containsString("grant_type=authorization_code"),
                        org.hamcrest.Matchers.containsString("client_id=test-client"),
                        org.hamcrest.Matchers.containsString("client_secret=test-client-secret"),
                        org.hamcrest.Matchers.containsString("code=test-code"),
                        org.hamcrest.Matchers.containsString("redirect_uri=https%3A%2F%2Fapi.example.test"))))
                .andRespond(withSuccess(response, MediaType.APPLICATION_JSON));
    }
    @Test void exchangesCodeAndUsesBearerTokenForUserInfo() {
        token("{\"access_token\":\"kakao-token\",\"refresh_token\":\"unused\"}");
        server.expect(requestTo("https://kapi.kakao.com/v2/user/me"))
                .andExpect(header("Authorization", "Bearer kakao-token"))
                .andRespond(withSuccess("{\"id\":1234567890123456,\"kakao_account\":{\"profile\":{\"nickname\":\"소현\"}}}", MediaType.APPLICATION_JSON));
        var user = adapter.exchange("test-code");
        assertThat(user.subject()).isEqualTo("1234567890123456");
        assertThat(user.nickname()).isEqualTo("소현");
        server.verify();
    }
    @Test void acceptsMissingOptionalProfile() {
        token("{\"access_token\":\"kakao-token\"}");
        server.expect(requestTo("https://kapi.kakao.com/v2/user/me"))
                .andRespond(withSuccess("{\"id\":42}", MediaType.APPLICATION_JSON));
        assertThat(adapter.exchange("test-code").nickname()).isNull();
    }
    @Test void rejectsMissingSubject() {
        token("{\"access_token\":\"kakao-token\"}");
        server.expect(requestTo("https://kapi.kakao.com/v2/user/me"))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        assertThatThrownBy(() -> adapter.exchange("test-code")).isInstanceOf(AuthException.class);
    }
    @Test void hidesUpstreamErrorBody() {
        server.expect(requestTo("https://kauth.kakao.com/oauth/token"))
                .andRespond(withBadRequest().body("sensitive-provider-response"));
        assertThatThrownBy(() -> adapter.exchange("test-code")).isInstanceOf(AuthException.class)
                .hasMessageNotContaining("sensitive-provider-response");
    }
    @Test void handlesTransportFailure() {
        server.expect(requestTo("https://kauth.kakao.com/oauth/token"))
                .andRespond(withException(new IOException("read timed out")));
        assertThatThrownBy(() -> adapter.exchange("test-code")).isInstanceOf(AuthException.class)
                .hasMessageNotContaining("read timed out");
    }
    @Test void rejectsEmptyTokenAndBlankCode() {
        assertThatThrownBy(() -> adapter.exchange(" ")).isInstanceOf(AuthException.class);
        token("{}");
        assertThatThrownBy(() -> adapter.exchange("test-code")).isInstanceOf(AuthException.class);
    }
    @Test void buildsAuthorizeUrlUsingOnlyConfiguredRedirect() {
        String url = adapter.authorizeUrl("nonce");
        assertThat(url).startsWith("https://kauth.kakao.com/oauth/authorize?")
                .contains("client_id=test-client", "state=nonce", "response_type=code")
                .doesNotContain("test-client-secret");
    }
}
