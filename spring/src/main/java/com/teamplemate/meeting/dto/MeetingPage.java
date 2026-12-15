package com.teamplemate.meeting.dto;

import java.util.List;

public record MeetingPage(List<MeetingResponse> items, String nextCursor) { }
