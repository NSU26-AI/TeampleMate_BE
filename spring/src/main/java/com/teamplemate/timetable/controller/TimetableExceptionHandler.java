package com.teamplemate.timetable.controller;

import com.teamplemate.shared.error.ApiErrors;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.AuthException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestValueException;
import org.springframework.web.bind.annotation.*;

@RestControllerAdvice(basePackageClasses = TimetableController.class)
public class TimetableExceptionHandler {
    private final ApiErrors errors;
    public TimetableExceptionHandler(ApiErrors errors) { this.errors = errors; }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ApiErrors.Body> domain(ApiException ex, HttpServletRequest request) {
        return errors.response(ex.code().status(), ex.code().name(), ex.getMessage(), request);
    }

    @ExceptionHandler(AuthException.class)
    ResponseEntity<ApiErrors.Body> authentication(AuthException ex, HttpServletRequest request) {
        return errors.response(ex.status(), ex.code(), ex.getMessage(), request);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ApiErrors.Body> validation(MethodArgumentNotValidException ex, HttpServletRequest request) {
        var fields = ex.getBindingResult().getFieldErrors().stream()
                .map(error -> new ApiErrors.FieldError(error.getField(), "입력값을 확인해 주세요.")).toList();
        return ResponseEntity.badRequest().body(new ApiErrors.Body("VALIDATION_ERROR", "입력값을 확인해 주세요.",
                (String) request.getAttribute("requestId"), fields));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MissingRequestValueException.class,
            MethodArgumentTypeMismatchException.class})
    ResponseEntity<ApiErrors.Body> invalid(HttpServletRequest request) {
        return errors.response(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "입력값을 확인해 주세요.", request);
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    ResponseEntity<ApiErrors.Body> unsupportedMediaType(HttpServletRequest request) {
        return errors.response(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "VALIDATION_ERROR", "JSON 형식으로 요청해 주세요.", request);
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiErrors.Body> unexpected(HttpServletRequest request) {
        return errors.response(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "요청을 처리하지 못했습니다.", request);
    }
}
