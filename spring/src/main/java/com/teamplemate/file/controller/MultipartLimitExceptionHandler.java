package com.teamplemate.file.controller;

import com.teamplemate.shared.error.ApiErrors;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;

@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class MultipartLimitExceptionHandler {
    private final ApiErrors errors;
    public MultipartLimitExceptionHandler(ApiErrors errors) { this.errors = errors; }
    @ExceptionHandler(MultipartException.class)
    ResponseEntity<ApiErrors.Body> malformed(HttpServletRequest request) {
        return errors.response(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "입력값을 확인해 주세요.", request);
    }
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<ApiErrors.Body> tooLarge(HttpServletRequest request) {
        return errors.response(HttpStatus.CONTENT_TOO_LARGE, "FILE_TOO_LARGE", "파일 크기 제한을 초과했습니다.", request);
    }
}
