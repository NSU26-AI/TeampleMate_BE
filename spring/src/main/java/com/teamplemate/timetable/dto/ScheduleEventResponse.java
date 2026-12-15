package com.teamplemate.timetable.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.teamplemate.timetable.entity.ScheduleEvent;
import java.time.format.DateTimeFormatter;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record ScheduleEventResponse(String id, String kind, String title, String location, String recurrence,
        Integer dayOfWeek, String startTime, String endTime, String startsAt, String endsAt,
        String validFrom, String validUntil, String timezone) {
    public static ScheduleEventResponse from(ScheduleEvent event) {
        var time = DateTimeFormatter.ofPattern("HH:mm");
        return new ScheduleEventResponse(event.getId().toString(), event.kind(), event.title(), event.location(), event.recurrence(),
                event.dayOfWeek() == null ? null : event.dayOfWeek().intValue(),
                event.startTime() == null ? null : event.startTime().format(time),
                event.endTime() == null ? null : event.endTime().format(time),
                event.startsAt() == null ? null : event.startsAt().toString(),
                event.endsAt() == null ? null : event.endsAt().toString(),
                event.validFrom() == null ? null : event.validFrom().toString(),
                event.validUntil() == null ? null : event.validUntil().toString(), event.timezone());
    }
    @Override public String toString() { return "ScheduleEventResponse[redacted]"; }
}
