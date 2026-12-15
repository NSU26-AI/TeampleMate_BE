package com.teamplemate.timetable.service;

import com.teamplemate.timetable.port.ParseFailure;
import com.teamplemate.timetable.port.TimetableParsePort.Event;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public final class TimetableDrafts {
    private TimetableDrafts() { }
    public static List<Event> validate(List<Event> events) {
        if (events == null || events.size() > 200) throw invalid();
        if (events.isEmpty()) throw new ParseFailure(ParseFailure.Code.NO_VALID_CONTENT);
        for (var event : events) {
            if (event == null || !text(event.title()) || event.dayOfWeek() < 1 || event.dayOfWeek() > 7
                    || !time(event.startTime()) || !time(event.endTime())
                    || event.startTime().compareTo(event.endTime()) >= 0
                    || (event.location() != null && !text(event.location()))) throw invalid();
        }
        var sorted = events.stream().distinct().sorted(Comparator.comparingInt(Event::dayOfWeek)
                .thenComparing(Event::startTime).thenComparing(Event::endTime)).toList();
        var result = new ArrayList<Event>();
        for (var event : sorted) {
            if (!result.isEmpty()) {
                var previous = result.getLast();
                if (previous.dayOfWeek() == event.dayOfWeek()
                        && event.startTime().compareTo(previous.endTime()) < 0) throw invalid();
            }
            result.add(event);
        }
        return List.copyOf(result);
    }
    private static boolean text(String text) {
        return text != null && !text.isBlank() && text.codePointCount(0, text.length()) <= 200
                && text.codePoints().noneMatch(Character::isISOControl);
    }
    private static boolean time(String time) {
        return time != null && time.matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]");
    }
    private static ParseFailure invalid() { return new ParseFailure(ParseFailure.Code.EXTRACTION_FAILED); }
}
