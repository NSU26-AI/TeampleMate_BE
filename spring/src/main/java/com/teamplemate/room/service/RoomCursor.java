package com.teamplemate.room.service;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

record RoomCursor(Instant createdAt, long roomId) {
    private static final Instant MIN_TIME = Instant.parse("0001-01-01T00:00:00Z");
    private static final Instant MAX_TIME = Instant.parse("9999-12-31T23:59:59.999999Z");

    static RoomCursor decode(String value, long userId) {
        if (value == null) return null;
        try {
            if (value.length() > 256 || !value.matches("[A-Za-z0-9_-]+")) throw new IllegalArgumentException();
            String[] fields = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8).split("\\|", -1);
            if (fields.length != 4 || !fields[0].equals("1") || !fields[1].equals(Long.toString(userId))
                    || !fields[3].matches("[1-9][0-9]*")) throw new IllegalArgumentException();
            Instant createdAt = Instant.parse(fields[2]);
            long roomId = Long.parseLong(fields[3]);
            if (createdAt.isBefore(MIN_TIME) || createdAt.isAfter(MAX_TIME)) throw new IllegalArgumentException();
            return new RoomCursor(createdAt, roomId);
        } catch (RuntimeException ex) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
    }

    String encode(long userId) {
        String value = "1|" + userId + "|" + createdAt + "|" + roomId;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }
}
