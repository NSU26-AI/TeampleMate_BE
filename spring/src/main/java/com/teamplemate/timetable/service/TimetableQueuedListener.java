package com.teamplemate.timetable.service;

import com.teamplemate.job.service.TimetableJobService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
@ConditionalOnProperty(name = "teamplemate.timetable.auto-start", havingValue = "true", matchIfMissing = true)
public class TimetableQueuedListener {
    private static final Logger log = LoggerFactory.getLogger(TimetableQueuedListener.class);
    private final TimetableWorker worker;
    private final TimetableJobService jobs;
    public TimetableQueuedListener(TimetableWorker worker, TimetableJobService jobs) { this.worker = worker; this.jobs = jobs; }
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onQueued(TimetableQueued event) {
        try { worker.execute(event.jobId()); }
        catch (TaskRejectedException ex) {
            try { jobs.fail(event.jobId(), "DEPENDENCY_UNAVAILABLE"); }
            catch (RuntimeException failure) { log.warn("시간표 작업 거절 상태 저장에 실패했습니다. jobId={}", event.jobId()); }
        }
    }
}
