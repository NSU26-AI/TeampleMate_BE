package com.teamplemate.timetable.service;

import com.teamplemate.file.service.TimetableSourceService;
import com.teamplemate.job.service.TimetableJobService;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.idempotency.IdempotencyService;
import com.teamplemate.shared.idempotency.IdempotentResponse;
import com.teamplemate.timetable.dto.Accepted;
import com.teamplemate.timetable.dto.FileInput;
import com.teamplemate.timetable.entity.Timetable;
import com.teamplemate.timetable.repository.TimetableRepository;
import com.teamplemate.user.service.UserService;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class TimetableStartService {
    private final TimetableRepository timetables;
    private final TimetableSourceService files;
    private final TimetableJobService jobs;
    private final UserService users;
    private final IdempotencyService idempotency;
    private final ApplicationEventPublisher events;
    private final JdbcTemplate jdbc;
    public TimetableStartService(TimetableRepository timetables, TimetableSourceService files, TimetableJobService jobs,
            UserService users, IdempotencyService idempotency, ApplicationEventPublisher events, JdbcTemplate jdbc) {
        this.timetables = timetables; this.files = files; this.jobs = jobs; this.users = users;
        this.idempotency = idempotency; this.events = events; this.jdbc = jdbc;
    }
    public IdempotentResponse<Accepted> start(long userId, String key, FileInput input) {
        users.requireActive(userId);
        long fileId = fileId(input);
        files.describe(userId, fileId);
        return idempotency.execute(idempotency.scope("user:" + userId, "POST", "/api/v1/users/me/timetables"),
                key, input, Accepted.class, () -> {
                    users.requireActive(userId);
                    files.describe(userId, fileId);
                    jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                            rs -> { }, "timetable-version:" + userId);
                    int version = Math.incrementExact(timetables.maxVersion(userId));
                    var timetable = timetables.saveAndFlush(Timetable.draft(userId, fileId, version));
                    long jobId = jobs.queue(userId, timetable.getId());
                    events.publishEvent(new TimetableQueued(jobId));
                    return new IdempotentResponse<>(202, new Accepted(Long.toString(jobId), "QUEUED", 2000));
                });
    }
    private static long fileId(FileInput input) {
        try {
            if (input == null || input.fileId() == null || !input.fileId().matches("[1-9][0-9]{0,18}")) throw new NumberFormatException();
            return Long.parseLong(input.fileId());
        } catch (NumberFormatException ex) { throw new ApiException(ErrorCode.VALIDATION_ERROR); }
    }
}
