package com.teamplemate.timetable.service;

import com.teamplemate.job.service.TimetableJobService;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.idempotency.IdempotencyService;
import com.teamplemate.shared.idempotency.IdempotentResponse;
import com.teamplemate.timetable.dto.TimetableConfirmation;
import com.teamplemate.timetable.dto.TimetableResponse;
import com.teamplemate.timetable.entity.ScheduleEvent;
import com.teamplemate.timetable.entity.Timetable;
import com.teamplemate.timetable.repository.ScheduleEventRepository;
import com.teamplemate.timetable.repository.TimetableRepository;
import com.teamplemate.user.service.UserService;
import java.time.Clock;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class TimetableConfirmService {
    private final TimetableRepository timetables;
    private final ScheduleEventRepository events;
    private final TimetableJobService jobs;
    private final TimetableQueryService query;
    private final UserService users;
    private final IdempotencyService idempotency;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public TimetableConfirmService(TimetableRepository timetables, ScheduleEventRepository events,
            TimetableJobService jobs, TimetableQueryService query, UserService users,
            IdempotencyService idempotency, JdbcTemplate jdbc, Clock clock) {
        this.timetables = timetables;
        this.events = events;
        this.jobs = jobs;
        this.query = query;
        this.users = users;
        this.idempotency = idempotency;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public IdempotentResponse<TimetableResponse> confirm(long userId, String rawId, String key, String rawBody) {
        long id = id(rawId);
        users.requireActive(userId);
        var body = TimetableConfirmation.read(rawBody);
        String route = "/api/v1/users/me/timetables/" + id + "/confirmation";
        return idempotency.execute(idempotency.scope("user:" + userId, "PUT", route), key, body,
                TimetableResponse.class, () -> persist(userId, id, TimetableConfirmation.parse(body)));
    }

    private IdempotentResponse<TimetableResponse> persist(long userId, long id, TimetableConfirmation input) {
        users.requireActive(userId);
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                rs -> { }, "timetable-version:" + userId);
        var target = timetables.lockByIdAndUserId(id, userId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (target.version() != input.version() || target.state() == Timetable.State.ARCHIVED) {
            throw new ApiException(ErrorCode.VERSION_CONFLICT);
        }
        if (jobs.hasPending(userId, id)) throw new ApiException(ErrorCode.INVALID_STATE);
        if (target.state() == Timetable.State.CONFIRMED) {
            var current = timetables.findFirstByUserIdAndStateOrderByVersionDesc(userId, Timetable.State.CONFIRMED);
            if (current.isEmpty() || !current.get().getId().equals(target.getId())) {
                throw new ApiException(ErrorCode.VERSION_CONFLICT);
            }
        }

        int nextVersion = Math.incrementExact(timetables.maxVersion(userId));
        var now = clock.instant();
        Timetable confirmed;
        if (target.state() == Timetable.State.DRAFT) {
            confirmed = target;
            var previousEvents = events.findByTimetableIdAndUserId(id, userId);
            events.deleteAll(previousEvents);
            events.flush();
            timetables.findByUserIdAndState(userId, Timetable.State.CONFIRMED).forEach(Timetable::archive);
            confirmed.confirm(nextVersion, now);
        } else {
            confirmed = target.revision(nextVersion, now);
            timetables.findByUserIdAndState(userId, Timetable.State.CONFIRMED).forEach(Timetable::archive);
            timetables.saveAndFlush(confirmed);
        }
        events.saveAllAndFlush(input.events().stream()
                .map(event -> ScheduleEvent.confirmedClass(userId, confirmed.getId(), event)).toList());
        timetables.flush();
        return new IdempotentResponse<>(200, query.response(confirmed, userId));
    }

    private static long id(String raw) {
        try {
            if (raw == null || !raw.matches("[1-9][0-9]{0,18}")) throw new NumberFormatException();
            return Long.parseLong(raw);
        } catch (NumberFormatException ex) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
    }
}
