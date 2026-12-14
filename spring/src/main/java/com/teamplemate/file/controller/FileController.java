package com.teamplemate.file.controller;

import com.teamplemate.file.dto.FileResponse;
import com.teamplemate.file.service.TimetableUploadService;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.util.Set;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartHttpServletRequest;
import org.springframework.web.util.WebUtils;

@RestController
@RequestMapping("/api/v1/files")
public class FileController {
    private final TimetableUploadService uploads;
    public FileController(TimetableUploadService uploads) { this.uploads = uploads; }

    @PostMapping
    public ResponseEntity<FileResponse> upload(@AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String key, HttpServletRequest raw) {
        var request = WebUtils.getNativeRequest(raw, MultipartHttpServletRequest.class);
        if (request == null) throw new ApiException(ErrorCode.UNSUPPORTED_FILE_TYPE);
        var parts = request.getMultiFileMap().get("file");
        String kind = request.getParameter("kind");
        if (kind == null || parts == null || parts.size() != 1 || request.getMultiFileMap().size() != 1
                || !Set.of("kind", "roomId").containsAll(request.getParameterMap().keySet())
                || request.getParameterMap().values().stream().anyMatch(values -> values.length != 1)) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        var response = uploads.upload(Long.parseLong(jwt.getSubject()), key, kind, request.getParameter("roomId"), parts.getFirst());
        return ResponseEntity.status(response.status()).body(response.body());
    }
}
