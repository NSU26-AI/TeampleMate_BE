package com.teamplemate.room.dto;

import java.time.Instant;

public record BusySlot(String memberId, Instant startsAt, Instant endsAt) { }
