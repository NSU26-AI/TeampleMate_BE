package com.teamplemate.room.port;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.teamplemate.room.service.RoomMemberService;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.AuthException;
import com.teamplemate.shared.error.ErrorCode;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

class CurrentMemberAdapterTest {
    private final RoomMemberService members = mock(RoomMemberService.class);
    private final CurrentMemberAdapter adapter = new CurrentMemberAdapter(members);

    @BeforeEach @AfterEach
    void clearContext() { SecurityContextHolder.clearContext(); }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void returnsRoomMemberIdentityAndDatabaseRole(boolean owner) {
        authenticate("41");
        when(members.requireActive(7L, 41L)).thenReturn(new RoomMemberService.MemberAccess(99L, owner));
        var result = adapter.require(7L);
        assertThat(result.memberId()).isEqualTo(99L);
        assertThat(result.owner()).isEqualTo(owner);
    }

    @ParameterizedTest
    @MethodSource("untrustedAuthentication")
    void rejectsMissingAnonymousNonJwtAndUnauthenticatedPrincipal(Authentication authentication) {
        SecurityContextHolder.getContext().setAuthentication(authentication);
        assertCode(ErrorCode.UNAUTHENTICATED, () -> adapter.require(7L));
        verifyNoInteractions(members);
    }

    static Stream<Authentication> untrustedAuthentication() {
        var jwt = jwt("41");
        jwt.setAuthenticated(false);
        return Stream.of(null,
                new AnonymousAuthenticationToken("test", "anonymousUser", List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS"))),
                UsernamePasswordAuthenticationToken.authenticated("41", "ignored", List.of()), jwt);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"0", "-1", "+1", "01", " 41", "abc", "9223372036854775808"})
    void malformedSubjectIs401WithoutCallingRoomService(String subject) {
        authenticate(subject);
        assertCode(ErrorCode.UNAUTHENTICATED, () -> adapter.require(7L));
        verifyNoInteractions(members);
    }

    @Test
    void translatesInactiveUserAuthenticationFailureForBController() {
        authenticate("41");
        when(members.requireActive(7L, 41L)).thenThrow(AuthException.unauthorized());
        assertCode(ErrorCode.UNAUTHENTICATED, () -> adapter.require(7L));
        verify(members).requireActive(7L, 41L);
    }

    @Test
    void membershipRejectionKeepsForbiddenContract() {
        authenticate("41");
        when(members.requireActive(7L, 41L)).thenThrow(new ApiException(ErrorCode.FORBIDDEN));
        assertCode(ErrorCode.FORBIDDEN, () -> adapter.require(7L));
    }

    private void authenticate(String subject) {
        SecurityContextHolder.getContext().setAuthentication(jwt(subject));
    }

    private static JwtAuthenticationToken jwt(String subject) {
        var builder = Jwt.withTokenValue("test-access-token").header("alg", "HS256")
                .claim("token_use", "access").claim("owner", true);
        if (subject != null) builder.subject(subject);
        return new JwtAuthenticationToken(builder.build(), List.of());
    }

    private void assertCode(ErrorCode code, org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class,
                ex -> assertThat(ex.code()).isEqualTo(code));
    }
}
