package com.teamplemate.room.controller;

import com.teamplemate.room.dto.JoinRoom;
import com.teamplemate.room.dto.RoomResponse;
import com.teamplemate.room.service.RoomJoinService;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/room-memberships")
public class RoomJoinController {
    private final RoomJoinService joins;

    public RoomJoinController(RoomJoinService joins) { this.joins = joins; }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<RoomResponse> join(@AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String key, @RequestBody JoinRoom input) {
        var result = joins.join(Long.parseLong(jwt.getSubject()), key, input);
        return ResponseEntity.status(result.status()).body(result.body());
    }
}
