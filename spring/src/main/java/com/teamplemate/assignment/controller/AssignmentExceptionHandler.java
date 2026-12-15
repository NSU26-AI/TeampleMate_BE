package com.teamplemate.assignment.controller;

import com.teamplemate.shared.error.ApiErrors;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.AuthException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestValueException;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(basePackageClasses = AssignmentController.class)
public class AssignmentExceptionHandler {
    private final ApiErrors errors;
    public AssignmentExceptionHandler(ApiErrors errors) { this.errors = errors; }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ApiErrors.Body> domain(ApiException ex, HttpServletRequest request) {
        return errors.response(ex.code().status(), ex.code().name(), ex.getMessage(), request);
    }

    @ExceptionHandler(AuthException.class)
    ResponseEntity<ApiErrors.Body> authentication(AuthException ex, HttpServletRequest request) {
        return errors.response(ex.status(), ex.code(), ex.getMessage(), request);
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HandlerMethodValidationException.class,
            HttpMessageNotReadableException.class, MissingRequestValueException.class})
    ResponseEntity<ApiErrors.Body> invalid(HttpServletRequest request) {
        return errors.response(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "입력값을 확인해 주세요.", request);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiErrors.Body> unexpected(HttpServletRequest request) {
        return errors.response(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "요청을 처리하지 못했습니다.", request);
    }
}
