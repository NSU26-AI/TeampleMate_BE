package com.teamplemate.shared.error;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
public class ApiErrors {
    public record FieldError(String field, String reason) {}
    public record Body(String code, String message, String requestId, List<FieldError> fieldErrors) {}
    private final ObjectMapper mapper;
    public ApiErrors(ObjectMapper mapper) { this.mapper = mapper; }

    public ResponseEntity<Body> response(HttpStatus status, String code, String message, HttpServletRequest request) {
        return ResponseEntity.status(status).body(body(code, message, request));
    }
    public void write(HttpServletRequest request, HttpServletResponse response, HttpStatus status,
                      String code, String message) throws IOException {
        response.setStatus(status.value());
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        mapper.writeValue(response.getOutputStream(), body(code, message, request));
    }
    private Body body(String code, String message, HttpServletRequest request) {
        return new Body(code, message, (String) request.getAttribute("requestId"), List.of());
    }
}
