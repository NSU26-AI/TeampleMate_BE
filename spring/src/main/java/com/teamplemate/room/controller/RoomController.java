package com.teamplemate.room.controller;

import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.dto.RoomResponse;
import com.teamplemate.room.service.RoomCreationService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/rooms")
public class RoomController {
    private final RoomCreationService creation;
    public RoomController(RoomCreationService creation) { this.creation = creation; }

    @PostMapping
    public ResponseEntity<RoomResponse> create(@AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String key, @RequestBody @Valid RoomInput input) {
        var response = creation.create(Long.parseLong(jwt.getSubject()), key, input);
        return ResponseEntity.status(response.status()).body(response.body());
    }
}
