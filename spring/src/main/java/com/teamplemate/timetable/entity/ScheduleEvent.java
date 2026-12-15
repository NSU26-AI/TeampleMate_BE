package com.teamplemate.timetable.entity;

import com.teamplemate.shared.entity.BaseEntity;
import com.teamplemate.timetable.port.TimetableParsePort.Event;
import com.teamplemate.timetable.dto.TimetableConfirmation.ClassEvent;
import jakarta.persistence.*;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import org.hibernate.annotations.JdbcType;
import org.hibernate.type.descriptor.jdbc.LocalTimeJdbcType;

@Entity
@Table(name = "schedule_events")
public class ScheduleEvent extends BaseEntity {
    @Column(name = "user_id", nullable = false) private long userId;
    @Column(name = "timetable_id") private Long timetableId;
    @Column(nullable = false, length = 20) private String kind;
    @Column(nullable = false, length = 200) private String title;
    @Column(length = 200) private String location;
    @Column(nullable = false, length = 20) private String recurrence;
    @Column(name = "day_of_week") private Short dayOfWeek;
    @JdbcType(LocalTimeJdbcType.class)
    @Column(name = "start_time") private LocalTime startTime;
    @JdbcType(LocalTimeJdbcType.class)
    @Column(name = "end_time") private LocalTime endTime;
    @Column(name = "starts_at") private Instant startsAt;
    @Column(name = "ends_at") private Instant endsAt;
    @Column(name = "valid_from") private LocalDate validFrom;
    @Column(name = "valid_until") private LocalDate validUntil;
    @Column(nullable = false, length = 50) private String timezone;
    protected ScheduleEvent() { }

    public static ScheduleEvent confirmedClass(long userId, long timetableId, ClassEvent input) {
        var event = new ScheduleEvent();
        event.userId = userId;
        event.timetableId = timetableId;
        event.kind = "CLASS";
        event.title = input.title();
        event.location = input.location();
        event.recurrence = input.recurrence();
        event.dayOfWeek = input.dayOfWeek();
        event.startTime = input.startTime();
        event.endTime = input.endTime();
        event.startsAt = input.startsAt();
        event.endsAt = input.endsAt();
        event.validFrom = input.validFrom();
        event.validUntil = input.validUntil();
        event.timezone = input.timezone();
        return event;
    }

    public static ScheduleEvent draftClass(long userId, long timetableId, Event input) {
        var event = new ScheduleEvent();
        event.userId = userId;
        event.timetableId = timetableId;
        event.kind = "CLASS";
        event.title = input.title();
        event.location = input.location();
        event.recurrence = "WEEKLY";
        event.dayOfWeek = (short) input.dayOfWeek();
        event.startTime = LocalTime.parse(input.startTime());
        event.endTime = LocalTime.parse(input.endTime());
        event.timezone = "Asia/Seoul";
        return event;
    }
    public String kind() { return kind; }
    public String title() { return title; }
    public String location() { return location; }
    public String recurrence() { return recurrence; }
    public Short dayOfWeek() { return dayOfWeek; }
    public LocalTime startTime() { return startTime; }
    public LocalTime endTime() { return endTime; }
    public Instant startsAt() { return startsAt; }
    public Instant endsAt() { return endsAt; }
    public LocalDate validFrom() { return validFrom; }
    public LocalDate validUntil() { return validUntil; }
    public String timezone() { return timezone; }
}
