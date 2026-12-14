package com.teamplemate.room.dto;

import java.time.OffsetDateTime;

public record InviteResponse(String id, String url, OffsetDateTime expiresAt) {
    @Override public String toString() { return "InviteResponse[id=" + id + ", url=redacted, expiresAt=" + expiresAt + "]"; }
}
