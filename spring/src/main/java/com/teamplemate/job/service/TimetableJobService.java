package com.teamplemate.job.service;

import com.teamplemate.job.entity.AsyncJob;
import com.teamplemate.job.repository.JobRepository;
import java.time.Clock;
import java.util.Optional;
import java.util.Set;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TimetableJobService {
    private static final Set<String> ERRORS = Set.of("EXTRACTION_FAILED", "NO_VALID_CONTENT", "DEPENDENCY_UNAVAILABLE", "INTERNAL_ERROR");
    private final JobRepository jobs;
    private final Clock clock;
    public TimetableJobService(JobRepository jobs, Clock clock) { this.jobs = jobs; this.clock = clock; }

    @Transactional(readOnly = true)
    public boolean hasPending(long userId, long timetableId) {
        return jobs.existsByOwnerUserIdAndKindAndResourceIdAndStatusIn(userId, AsyncJob.Kind.TIMETABLE_PARSE,
                timetableId, List.of(AsyncJob.Status.QUEUED, AsyncJob.Status.RUNNING));
    }

    @Transactional
    public long queue(long userId, long timetableId) {
        return jobs.saveAndFlush(AsyncJob.timetable(userId, timetableId)).getId();
    }

    @Transactional
    public Optional<Claim> claim(long jobId) {
        return jobs.lockById(jobId).filter(this::privateTimetable).filter(job -> job.begin(clock.instant()))
                .map(this::claimOf);
    }

    @Transactional
    public Optional<Claim> running(long jobId) {
        return jobs.lockById(jobId).filter(this::privateTimetable)
                .filter(job -> job.status() == AsyncJob.Status.RUNNING).map(this::claimOf);
    }

    @Transactional
    public void succeed(long jobId) {
        jobs.lockById(jobId).filter(this::privateTimetable).ifPresent(job -> job.succeed(clock.instant()));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void fail(long jobId, String code) {
        String safeCode = code != null && ERRORS.contains(code) ? code : "INTERNAL_ERROR";
        jobs.lockById(jobId).filter(this::privateTimetable).ifPresent(job -> job.fail(safeCode, clock.instant()));
    }

    private boolean privateTimetable(AsyncJob job) {
        return job.kind() == AsyncJob.Kind.TIMETABLE_PARSE && job.roomId() == null && job.resourceId() != null;
    }
    private Claim claimOf(AsyncJob job) { return new Claim(job.getId(), job.ownerUserId(), job.resourceId()); }
    public record Claim(long jobId, long userId, long timetableId) { }
}
