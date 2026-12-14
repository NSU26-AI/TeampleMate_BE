package com.teamplemate.room.controller;

import com.teamplemate.room.dto.InvitePreview;
import com.teamplemate.room.service.InvitePreviewService;
import com.teamplemate.shared.security.InviteTokenMaskingFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class InvitePreviewController {
    private final InvitePreviewService previews;
    public InvitePreviewController(InvitePreviewService previews) { this.previews = previews; }

    @GetMapping("/api/v1/invites/{token}")
    public InvitePreview preview(HttpServletRequest request) {
        return previews.preview(InviteTokenMaskingFilter.token(request));
    }
}
