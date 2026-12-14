package com.teamplemate.auth;

import com.teamplemate.auth.service.OAuthStateService;
import com.teamplemate.shared.error.AuthException;
import com.teamplemate.shared.security.TokenSecrets;
import java.time.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class OAuthStateServiceTest {
    private final Instant now = Instant.parse("2026-12-14T00:00:00Z");
    private final OAuthStateService service = at(now);
    private OAuthStateService at(Instant instant) {
        return new OAuthStateService(AuthTestProperties.properties(), Clock.fixed(instant, ZoneOffset.UTC));
    }
    @Test void acceptsSignedCookieAndMatchingQuery() {
        var state = service.create();
        service.verify(state.query(), state.cookie());
        assertThat(state.query()).hasSize(43);
        assertThat(service.create().query()).isNotEqualTo(state.query());
    }
    @Test void rejectsMissingMismatchedAndTamperedState() {
        var state = service.create();
        assertThatThrownBy(() -> service.verify(null, state.cookie())).isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> service.verify(state.query(), null)).isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> service.verify(TokenSecrets.random(), state.cookie())).isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> service.verify(state.query(), state.cookie() + "x")).isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> service.verify(state.query(), state.query() + ".999999999999.fake")).isInstanceOf(AuthException.class);
    }
    @Test void rejectsExpiredAndFutureDatedCookies() {
        var state = service.create();
        assertThatThrownBy(() -> at(now.plusSeconds(300)).verify(state.query(), state.cookie())).isInstanceOf(AuthException.class);
        assertThatThrownBy(() -> at(now.minusSeconds(1)).verify(state.query(), state.cookie())).isInstanceOf(AuthException.class);
    }
}
