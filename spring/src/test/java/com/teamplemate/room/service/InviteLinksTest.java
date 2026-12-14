package com.teamplemate.room.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.teamplemate.room.dto.InviteResponse;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.security.AuthProperties;
import java.net.URI;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;

class InviteLinksTest {
    private final AuthProperties auth = mock(AuthProperties.class);
    private final String secret = "invite-only-test-key-at-least-32-bytes-long";

    @Test
    void rejectsMissingShortBlankAndAuthenticationKeys() {
        when(auth.jwtSecret()).thenReturn("jwt-test-key-at-least-32-bytes-long");
        when(auth.stateSecret()).thenReturn("state-test-key-at-least-32-bytes-long");
        when(auth.csrfSecret()).thenReturn("csrf-test-key-at-least-32-bytes-long");
        for (String key : List.of("", "short", " ".repeat(32), auth.jwtSecret(), auth.stateSecret(), auth.csrfSecret())) {
            assertThatThrownBy(() -> new InviteLinks(key, auth).requireConfigured())
                    .isInstanceOfSatisfying(ApiException.class,
                            ex -> assertThat(ex.code()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE));
        }
    }

    @Test
    void tokenIsStableOnlyForSameRoomActorKeyExpiryAndSecret() {
        var links = new InviteLinks(secret, auth);
        Instant expiry = Instant.parse("2027-01-01T00:00:00Z");
        String token = links.token(1, 2, "key", expiry);
        assertThat(token).matches("[A-Za-z0-9_-]{43}");
        assertThat(links.token(1, 2, "key", expiry)).isEqualTo(token);
        assertThat(links.token(2, 2, "key", expiry)).isNotEqualTo(token);
        assertThat(links.token(1, 3, "key", expiry)).isNotEqualTo(token);
        assertThat(links.token(1, 2, "other", expiry)).isNotEqualTo(token);
        assertThat(links.token(1, 2, "key", expiry.plusSeconds(1))).isNotEqualTo(token);
        assertThat(new InviteLinks(secret + "other", auth).token(1, 2, "key", expiry)).isNotEqualTo(token);
    }

    @Test
    void frontendUrlAndResponseStringDoNotRevealTokenInToString() {
        when(auth.frontendOrigin()).thenReturn(URI.create("https://app.example.test"));
        var links = new InviteLinks(secret, auth);
        String url = links.urlPrefix() + links.token(1, 2, "key", Instant.EPOCH);
        assertThat(url).startsWith("https://app.example.test/invites/");
        assertThat(new InviteResponse("1", url, Instant.EPOCH.atOffset(ZoneOffset.UTC)).toString())
                .doesNotContain(url).contains("redacted");
    }
}
