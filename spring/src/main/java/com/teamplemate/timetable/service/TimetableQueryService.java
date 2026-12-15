package com.teamplemate.timetable.service;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.timetable.dto.ScheduleEventResponse;
import com.teamplemate.timetable.dto.TimetableResponse;
import com.teamplemate.timetable.entity.Timetable;
import com.teamplemate.timetable.repository.ScheduleEventRepository;
import com.teamplemate.timetable.repository.TimetableRepository;
import com.teamplemate.user.service.UserService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TimetableQueryService {
    private final TimetableRepository timetables;
    private final ScheduleEventRepository events;
    private final UserService users;
    public TimetableQueryService(TimetableRepository timetables, ScheduleEventRepository events, UserService users) {
        this.timetables = timetables; this.events = events; this.users = users;
    }
    @Transactional(readOnly = true)
    public TimetableResponse get(long userId, String rawId) {
        long id = id(rawId);
        users.requireActive(userId);
        var timetable = timetables.findByIdAndUserId(id, userId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        return response(timetable, userId);
    }
    @Transactional(readOnly = true)
    public TimetableResponse current(long userId) {
        users.requireActive(userId);
        var timetable = timetables.findFirstByUserIdAndStateOrderByVersionDesc(userId, Timetable.State.CONFIRMED)
                .orElseThrow(() -> new ApiException(ErrorCode.TIMETABLE_NOT_FOUND));
        return response(timetable, userId);
    }
    @Transactional(readOnly = true)
    public boolean hasConfirmed(long userId) {
        users.requireActive(userId);
        return timetables.existsByUserIdAndState(userId, Timetable.State.CONFIRMED);
    }
    TimetableResponse response(Timetable timetable, long userId) {
        var classes = events.findByTimetableIdAndUserIdOrderByDayOfWeekAscStartTimeAscIdAsc(timetable.getId(), userId)
                .stream().map(ScheduleEventResponse::from).toList();
        return new TimetableResponse(timetable.getId().toString(), timetable.state().name(), timetable.version(), classes);
    }
    private static long id(String raw) {
        try {
            if (raw == null || !raw.matches("[1-9][0-9]{0,18}")) throw new NumberFormatException();
            return Long.parseLong(raw);
        } catch (NumberFormatException ex) { throw new ApiException(ErrorCode.VALIDATION_ERROR); }
    }
}
