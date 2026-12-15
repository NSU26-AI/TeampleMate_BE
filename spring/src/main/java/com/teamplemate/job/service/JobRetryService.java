package com.teamplemate.job.service;

import com.teamplemate.file.service.TimetableSourceService;
import com.teamplemate.job.entity.AsyncJob;
import com.teamplemate.job.repository.JobRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.idempotency.IdempotencyService;
import com.teamplemate.shared.idempotency.IdempotentResponse;
import com.teamplemate.timetable.dto.Accepted;
import com.teamplemate.timetable.entity.Timetable;
import com.teamplemate.timetable.repository.ScheduleEventRepository;
import com.teamplemate.timetable.repository.TimetableRepository;
import com.teamplemate.timetable.service.TimetableQueued;
import com.teamplemate.user.service.UserService;
import java.util.List;
import java.util.Map;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

@Service
public class JobRetryService {
    private final JobRepository jobs;
    private final TimetableRepository timetables;
    private final ScheduleEventRepository scheduleEvents;
    private final TimetableSourceService files;
    private final TimetableJobService timetableJobs;
    private final UserService users;
    private final IdempotencyService idempotency;
    private final ApplicationEventPublisher events;

    public JobRetryService(JobRepository jobs, TimetableRepository timetables,
            ScheduleEventRepository scheduleEvents, TimetableSourceService files,
            TimetableJobService timetableJobs, UserService users, IdempotencyService idempotency,
            ApplicationEventPublisher events) {
        this.jobs = jobs;
        this.timetables = timetables;
        this.scheduleEvents = scheduleEvents;
        this.files = files;
        this.timetableJobs = timetableJobs;
        this.users = users;
        this.idempotency = idempotency;
        this.events = events;
    }

    public IdempotentResponse<Accepted> retry(long userId, String rawId, String key, byte[] body) {
        long jobId = id(rawId);
        if (body != null && body.length != 0) throw new ApiException(ErrorCode.VALIDATION_ERROR);
        users.requireActive(userId);
        own(userId, jobId);
        String route = "/api/v1/jobs/" + jobId + "/retries";
        return idempotency.execute(idempotency.scope("user:" + userId, "POST", route), key,
                Map.of(), Accepted.class, () -> persist(userId, jobId));
    }

    private IdempotentResponse<Accepted> persist(long userId, long jobId) {
        users.requireActive(userId);
        var original = jobs.lockById(jobId)
                .filter(job -> job.ownerUserId() == userId && job.kind() == AsyncJob.Kind.TIMETABLE_PARSE
                        && job.roomId() == null && job.resourceId() != null)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (original.status() != AsyncJob.Status.FAILED) throw new ApiException(ErrorCode.INVALID_STATE);
        long timetableId = original.resourceId();
        var timetable = timetables.lockByIdAndUserId(timetableId, userId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (timetable.state() != Timetable.State.DRAFT || timetable.sourceFileId() == null
                || !scheduleEvents.findByTimetableIdAndUserId(timetableId, userId).isEmpty()
                || jobs.existsByOwnerUserIdAndKindAndResourceIdAndStatusIn(userId,
                    AsyncJob.Kind.TIMETABLE_PARSE, timetableId,
                    List.of(AsyncJob.Status.QUEUED, AsyncJob.Status.RUNNING, AsyncJob.Status.SUCCEEDED))) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        files.describe(userId, timetable.sourceFileId());
        long retryId = timetableJobs.queue(userId, timetableId);
        events.publishEvent(new TimetableQueued(retryId));
        return new IdempotentResponse<>(202, new Accepted(Long.toString(retryId), "QUEUED", 2000));
    }

    private AsyncJob own(long userId, long jobId) {
        return jobs.findByIdAndOwnerUserId(jobId, userId)
                .filter(job -> job.kind() == AsyncJob.Kind.TIMETABLE_PARSE
                        && job.roomId() == null && job.resourceId() != null)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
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
