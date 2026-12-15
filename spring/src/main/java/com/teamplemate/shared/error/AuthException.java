package com.teamplemate.shared.error;

import org.springframework.http.HttpStatus;

/** 인증·사용자 API의 오류. 기존 B 도메인의 ApiException 계약과 분리한다. */
public class AuthException extends RuntimeException {
    private final HttpStatus status;
    private final String code;

    public AuthException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }
    public HttpStatus status() { return status; }
    public String code() { return code; }
    public static AuthException unauthorized() {
        return new AuthException(HttpStatus.UNAUTHORIZED, "UNAUTHENTICATED", "다시 로그인해 주세요.");
    }
    public static AuthException forbidden() {
        return new AuthException(HttpStatus.FORBIDDEN, "FORBIDDEN", "허용되지 않은 요청입니다.");
    }
    public static AuthException versionConflict() {
        return new AuthException(HttpStatus.CONFLICT, "VERSION_CONFLICT", "다른 곳에서 먼저 변경했습니다. 새로 불러온 뒤 다시 시도해 주세요.");
    }
    public static AuthException validation() {
        return new AuthException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "입력값을 확인해 주세요.");
    }
}
