package com.teamplemate.shared.error;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.bind.ServletRequestBindingException;

@RestControllerAdvice(basePackages = {"com.teamplemate.auth", "com.teamplemate.user"})
public class AuthExceptionHandler {
    private final ApiErrors errors;
    public AuthExceptionHandler(ApiErrors errors) { this.errors = errors; }

    @ExceptionHandler(AuthException.class)
    ResponseEntity<ApiErrors.Body> handle(AuthException ex, HttpServletRequest request) {
        return errors.response(ex.status(), ex.code(), ex.getMessage(), request);
    }
    @ExceptionHandler(OptimisticLockingFailureException.class)
    ResponseEntity<ApiErrors.Body> versionConflict(HttpServletRequest request) {
        AuthException ex = AuthException.versionConflict();
        return errors.response(ex.status(), ex.code(), ex.getMessage(), request);
    }
    @ExceptionHandler(ServletRequestBindingException.class)
    ResponseEntity<ApiErrors.Body> badRequest(HttpServletRequest request) {
        return errors.response(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "요청 값을 확인해 주세요.", request);
    }
    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiErrors.Body> unexpected(HttpServletRequest request) {
        // 요청/외부 응답 원문에는 인가 코드와 토큰이 있을 수 있어 기록하지 않는다.
        return errors.response(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "요청을 처리하지 못했습니다.", request);
    }
}
