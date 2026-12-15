package com.teamplemate.timetable.port;

import java.util.List;

public interface TimetableParsePort {
    List<Event> parse(String mimeType, byte[] image);
    record Event(String title, int dayOfWeek, String startTime, String endTime, String location) {
        @Override public String toString() { return "TimetableEvent[redacted]"; }
    }
}
