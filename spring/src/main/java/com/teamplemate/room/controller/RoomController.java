package com.teamplemate.room.controller;

import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.dto.RoomPage;
import com.teamplemate.room.service.RoomSettingsService;
import com.teamplemate.room.dto.RoomResponse;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.room.service.RoomListService;
import com.teamplemate.room.service.RoomHomeService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/rooms")
public class RoomController {
    private final RoomCreationService creation;
    private final RoomListService lists;
    private final RoomHomeService homes;
    private final RoomSettingsService settings;
    public RoomController(RoomCreationService creation, RoomListService lists, RoomHomeService homes,
            RoomSettingsService settings) {
        this.creation = creation;
        this.lists = lists;
        this.homes = homes;
        this.settings = settings;
    }

    @GetMapping
    public RoomPage list(@AuthenticationPrincipal Jwt jwt, @RequestParam(required = false) String cursor,
            @RequestParam(required = false) String limit) {
        return lists.list(Long.parseLong(jwt.getSubject()), cursor, limit);
    }

    @GetMapping("/{roomId}")
    public RoomResponse home(@PathVariable String roomId) {
        return homes.get(roomId);
    }

    @PatchMapping(path = "/{roomId}", consumes = "application/json")
    public RoomResponse patch(@PathVariable String roomId, @RequestBody String body) {
        return settings.patch(roomId, body);
    }

    @PostMapping
    public ResponseEntity<RoomResponse> create(@AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") String key, @RequestBody @Valid RoomInput input) {
        var response = creation.create(Long.parseLong(jwt.getSubject()), key, input);
        return ResponseEntity.status(response.status()).body(response.body());
    }
}
