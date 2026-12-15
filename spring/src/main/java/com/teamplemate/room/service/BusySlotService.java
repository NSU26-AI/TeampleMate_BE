package com.teamplemate.room.service;

import com.teamplemate.room.dto.BusySlot;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.CurrentMemberPort;
import java.sql.Timestamp;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class BusySlotService {
    private final CurrentMemberPort currentMember;
    private final JdbcTemplate jdbc;
    public BusySlotService(CurrentMemberPort currentMember, JdbcTemplate jdbc) {
        this.currentMember = currentMember;
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public List<BusySlot> get(String rawRoomId, String rawFrom, String rawTo) {
        long roomId = roomId(rawRoomId);
        Instant from = instant(rawFrom);
        Instant to = instant(rawTo);
        if (!from.isBefore(to) || Duration.between(from, to).compareTo(Duration.ofDays(366)) > 0) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        currentMember.require(roomId);
        return busySlots(roomId, from, to);
    }

    /**
     * 로그인한 팀원 확인 없이 바쁜 구간만 계산한다(이슈 #109로 get에서 계산 부분을 빼냈다. get의 동작은 그대로다).
     * 호출하는 쪽이 방과 권한을 이미 확인했다는 전제다. 에이전트 도구 API(AGENT_SERVICE)에는 로그인한 팀원이 없어서
     * get을 쓸 수 없기 때문에 B의 담당 후보 어댑터(task/port)가 이 메서드를 부른다.
     * 구간 검증(from &lt; to, 최대 366일)은 호출자가 한다.
     */
    @Transactional(readOnly = true)
    public List<BusySlot> busySlots(long roomId, Instant from, Instant to) {
        List<Event> events = jdbc.query("""
                SELECT m.id, e.recurrence, e.day_of_week, e.start_time, e.end_time,
                       e.starts_at, e.ends_at, e.valid_from, e.valid_until, e.timezone
                  FROM room_members m
                  JOIN users u ON u.id = m.user_id AND u.status = 'ACTIVE'
                  JOIN schedule_events e ON e.user_id = m.user_id
                  LEFT JOIN timetables t ON t.id = e.timetable_id AND t.user_id = m.user_id
                 WHERE m.room_id = ? AND m.status = 'ACTIVE'
                   AND (e.timetable_id IS NULL OR t.state = 'CONFIRMED')
                """, (rs, row) -> new Event(rs.getLong(1), rs.getString(2), rs.getObject(3, Short.class),
                rs.getObject(4, LocalTime.class), rs.getObject(5, LocalTime.class),
                timestamp(rs.getTimestamp(6)), timestamp(rs.getTimestamp(7)),
                rs.getObject(8, LocalDate.class), rs.getObject(9, LocalDate.class), rs.getString(10)), roomId);
        var result = new ArrayList<BusySlot>();
        for (Event event : events) {
            if ("ONCE".equals(event.recurrence())) {
                add(result, event.memberId(), event.startsAt(), event.endsAt(), from, to);
            } else if ("WEEKLY".equals(event.recurrence())) {
                expand(event, from, to, result);
            }
        }
        result.sort(Comparator.comparing(BusySlot::startsAt).thenComparing(BusySlot::endsAt)
                .thenComparing(slot -> Long.parseLong(slot.memberId())));
        return List.copyOf(result);
    }

    private static void expand(Event event, Instant from, Instant to, List<BusySlot> result) {
        ZoneId zone = ZoneId.of(event.timezone());
        LocalDate first = from.atZone(zone).toLocalDate().minusDays(1);
        LocalDate last = to.atZone(zone).toLocalDate();
        if (event.validFrom() != null && first.isBefore(event.validFrom())) first = event.validFrom();
        if (event.validUntil() != null && last.isAfter(event.validUntil())) last = event.validUntil();
        if (first.isAfter(last)) return;
        LocalDate day = first.with(TemporalAdjusters.nextOrSame(java.time.DayOfWeek.of(event.dayOfWeek())));
        while (!day.isAfter(last)) {
            Instant start = day.atTime(event.startTime()).atZone(zone).toInstant();
            Instant end = day.atTime(event.endTime()).atZone(zone).toInstant();
            add(result, event.memberId(), start, end, from, to);
            day = day.plusWeeks(1);
        }
    }

    private static void add(List<BusySlot> result, long memberId, Instant start, Instant end, Instant from, Instant to) {
        if (start.isBefore(to) && end.isAfter(from)) {
            result.add(new BusySlot(Long.toString(memberId), start.isBefore(from) ? from : start,
                    end.isAfter(to) ? to : end));
        }
    }
    private static Instant timestamp(Timestamp value) { return value == null ? null : value.toInstant(); }
    private static Instant instant(String raw) {
        try {
            return OffsetDateTime.parse(raw).toInstant();
        } catch (DateTimeException | NullPointerException ex) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
    }
    private static long roomId(String raw) {
        try {
            if (raw == null || !raw.matches("[1-9][0-9]{0,18}")) throw new NumberFormatException();
            return Long.parseLong(raw);
        } catch (NumberFormatException ex) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
    }
    private record Event(long memberId, String recurrence, Short dayOfWeek, LocalTime startTime,
            LocalTime endTime, Instant startsAt, Instant endsAt, LocalDate validFrom, LocalDate validUntil,
            String timezone) { }
}
