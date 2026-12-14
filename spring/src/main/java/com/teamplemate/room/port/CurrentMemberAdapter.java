package com.teamplemate.room.port;

import com.teamplemate.room.service.RoomMemberService;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.AuthException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.CurrentMemberPort;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;

@Component
public class CurrentMemberAdapter implements CurrentMemberPort {
    private final RoomMemberService members;

    public CurrentMemberAdapter(RoomMemberService members) { this.members = members; }

    @Override
    public CurrentMember require(long roomId) {
        long userId = userId();
        try {
            var member = members.requireActive(roomId, userId);
            return new CurrentMember(member.memberId(), member.owner());
        } catch (AuthException ex) {
            throw new ApiException(ErrorCode.UNAUTHENTICATED);
        }
    }

    private static long userId() {
        var authentication = SecurityContextHolder.getContext().getAuthentication();
        if (!(authentication instanceof JwtAuthenticationToken jwt) || !jwt.isAuthenticated()) {
            throw new ApiException(ErrorCode.UNAUTHENTICATED);
        }
        String subject = jwt.getToken().getSubject();
        if (subject == null || !subject.matches("[1-9][0-9]*")) {
            throw new ApiException(ErrorCode.UNAUTHENTICATED);
        }
        try {
            return Long.parseLong(subject);
        } catch (NumberFormatException ex) {
            throw new ApiException(ErrorCode.UNAUTHENTICATED);
        }
    }
}
