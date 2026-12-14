package com.teamplemate.room.dto;

import java.util.List;

public record RoomPage(List<RoomResponse> items, String nextCursor) { }
