package com.teamplemate.timetable.service;

import com.teamplemate.file.service.TimetableSourceService;
import com.teamplemate.job.service.TimetableJobService;
import com.teamplemate.timetable.port.ParseFailure;
import com.teamplemate.timetable.port.TimetableParsePort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

@Component
public class TimetableWorker {
    private static final Logger log = LoggerFactory.getLogger(TimetableWorker.class);
    private final TimetableWorkService work;
    private final TimetableSourceService files;
    private final TimetableParsePort ai;
    private final TimetableJobService jobs;
    public TimetableWorker(TimetableWorkService work, TimetableSourceService files, TimetableParsePort ai, TimetableJobService jobs) {
        this.work = work; this.files = files; this.ai = ai; this.jobs = jobs;
    }
    @Async("timetableExecutor")
    public void execute(long jobId) {
        try {
            var source = work.claim(jobId);
            if (source.isEmpty()) return;
            byte[] image = files.read(source.get());
            work.complete(jobId, ai.parse(source.get().mimeType(), image));
        } catch (ParseFailure ex) { fail(jobId, ex.code()); }
        catch (com.teamplemate.shared.error.ApiException ex) {
            fail(jobId, ex.code() == com.teamplemate.shared.error.ErrorCode.DEPENDENCY_UNAVAILABLE
                    ? "DEPENDENCY_UNAVAILABLE" : "INTERNAL_ERROR");
        } catch (RuntimeException ex) { fail(jobId, "INTERNAL_ERROR"); }
    }
    private void fail(long jobId, String code) {
        try { jobs.fail(jobId, code); }
        catch (RuntimeException ex) { log.warn("시간표 작업 실패 상태 저장에 실패했습니다. jobId={}", jobId); }
    }
}
