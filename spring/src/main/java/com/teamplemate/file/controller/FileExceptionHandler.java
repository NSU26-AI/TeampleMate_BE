package com.teamplemate.file.controller;

import com.teamplemate.shared.error.ApiErrors;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.AuthException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MissingRequestValueException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

@RestControllerAdvice(basePackageClasses = FileController.class)
public class FileExceptionHandler {
    private final ApiErrors errors;
    public FileExceptionHandler(ApiErrors errors) { this.errors = errors; }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ApiErrors.Body> domain(ApiException ex, HttpServletRequest request) {
        return errors.response(ex.code().status(), ex.code().name(), ex.getMessage(), request);
    }
    @ExceptionHandler(AuthException.class)
    ResponseEntity<ApiErrors.Body> auth(AuthException ex, HttpServletRequest request) {
        return errors.response(ex.status(), ex.code(), ex.getMessage(), request);
    }
    @ExceptionHandler({MissingRequestValueException.class, MissingServletRequestPartException.class, MultipartException.class})
    ResponseEntity<ApiErrors.Body> invalid(HttpServletRequest request) {
        return errors.response(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "입력값을 확인해 주세요.", request);
    }
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    ResponseEntity<ApiErrors.Body> unsupported(HttpServletRequest request) {
        return errors.response(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_FILE_TYPE", "multipart/form-data 형식으로 요청해 주세요.", request);
    }
    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiErrors.Body> unexpected(HttpServletRequest request) {
        return errors.response(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "요청을 처리하지 못했습니다.", request);
    }
}
