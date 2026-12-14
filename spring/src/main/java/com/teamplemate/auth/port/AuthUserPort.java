package com.teamplemate.auth.port;

public interface AuthUserPort {
    long signIn(String kakaoSubject, String nickname);
    void requireActive(long userId);
}
