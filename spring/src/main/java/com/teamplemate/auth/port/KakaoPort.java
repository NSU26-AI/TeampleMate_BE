package com.teamplemate.auth.port;

public interface KakaoPort {
    record Identity(String subject, String nickname) {}
    Identity exchange(String code);
    String authorizeUrl(String state);
}
