package com.teamplemate.meeting.service;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

record MeetingCursor(Instant createdAt, long id) {
    static MeetingCursor decode(String raw, long roomId) {
        if (raw == null) return null;
        try {
            if (raw.length() > 256 || !raw.matches("[A-Za-z0-9_-]+")) throw new IllegalArgumentException();
            String[] parts = new String(Base64.getUrlDecoder().decode(raw), StandardCharsets.UTF_8).split("\\|", -1);
            if (parts.length != 4 || !parts[0].equals("1") || !parts[1].equals(Long.toString(roomId))
                    || !parts[3].matches("[1-9][0-9]*")) throw new IllegalArgumentException();
            Instant created = Instant.parse(parts[2]);
            if (created.isBefore(Instant.parse("0001-01-01T00:00:00Z"))
                    || created.isAfter(Instant.parse("9999-12-31T23:59:59.999999Z"))) {
                throw new IllegalArgumentException();
            }
            return new MeetingCursor(created, Long.parseLong(parts[3]));
        } catch (RuntimeException ex) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
    }

    String encode(long roomId) {
        String value = "1|" + roomId + "|" + createdAt + "|" + id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }
}
