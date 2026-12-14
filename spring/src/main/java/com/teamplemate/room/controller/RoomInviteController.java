package com.teamplemate.room.controller;

import com.teamplemate.room.dto.InviteResponse;
import com.teamplemate.room.service.RoomInviteService;
import com.teamplemate.room.service.RoomInviteRevocationService;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}/invites")
public class RoomInviteController {
    private final RoomInviteService invites;
    private final RoomInviteRevocationService revocations;
    public RoomInviteController(RoomInviteService invites, RoomInviteRevocationService revocations) {
        this.invites = invites;
        this.revocations = revocations;
    }

    @PostMapping
    public ResponseEntity<InviteResponse> issue(@PathVariable String roomId,
            @RequestHeader("Idempotency-Key") String key, @RequestBody(required = false) byte[] body) {
        if (body != null && body.length != 0) throw new ApiException(ErrorCode.VALIDATION_ERROR);
        var response = invites.issue(roomId, key);
        return ResponseEntity.status(response.status()).body(response.body());
    }

    @DeleteMapping("/{inviteId}")
    public ResponseEntity<Void> revoke(@PathVariable String roomId, @PathVariable String inviteId,
            @RequestBody(required = false) byte[] body) {
        if (body != null && body.length != 0) throw new ApiException(ErrorCode.VALIDATION_ERROR);
        revocations.revoke(roomId, inviteId);
        return ResponseEntity.noContent().build();
    }
}
