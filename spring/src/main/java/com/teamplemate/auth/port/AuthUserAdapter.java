package com.teamplemate.auth.port;

import com.teamplemate.user.service.UserService;
import org.springframework.stereotype.Component;

@Component
public class AuthUserAdapter implements AuthUserPort {
    private final UserService users;
    public AuthUserAdapter(UserService users) { this.users = users; }
    @Override public long signIn(String subject, String nickname) { return users.signIn(subject, nickname); }
    @Override public void requireActive(long userId) { users.requireActive(userId); }
}
