package com.teamplemate.room.dto;

import java.time.OffsetDateTime;

public record InvitePreview(String roomName, OffsetDateTime deadlineAt, String contributionNotice) { }
