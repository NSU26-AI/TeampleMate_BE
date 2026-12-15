package com.teamplemate.timetable.dto;

import java.util.List;

public record TimetableResponse(String id, String state, int version, List<ScheduleEventResponse> events) { }
