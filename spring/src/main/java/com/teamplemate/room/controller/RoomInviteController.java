package com.teamplemate.room.controller;

import com.teamplemate.room.dto.InviteResponse;
import com.teamplemate.room.service.RoomInviteService;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}/invites")
public class RoomInviteController {
    private final RoomInviteService invites;
    public RoomInviteController(RoomInviteService invites) { this.invites = invites; }

    @PostMapping
    public ResponseEntity<InviteResponse> issue(@PathVariable String roomId,
            @RequestHeader("Idempotency-Key") String key, @RequestBody(required = false) byte[] body) {
        if (body != null && body.length != 0) throw new ApiException(ErrorCode.VALIDATION_ERROR);
        var response = invites.issue(roomId, key);
        return ResponseEntity.status(response.status()).body(response.body());
    }
}
