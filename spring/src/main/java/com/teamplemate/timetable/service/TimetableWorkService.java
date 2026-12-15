package com.teamplemate.timetable.service;

import com.teamplemate.file.service.TimetableSourceService;
import com.teamplemate.job.service.TimetableJobService;
import com.teamplemate.timetable.entity.Timetable;
import com.teamplemate.timetable.entity.ScheduleEvent;
import com.teamplemate.timetable.repository.ScheduleEventRepository;
import com.teamplemate.timetable.port.TimetableParsePort.Event;
import com.teamplemate.timetable.repository.TimetableRepository;
import com.teamplemate.user.service.UserService;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
public class TimetableWorkService {
    private final TimetableJobService jobs;
    private final TimetableRepository timetables;
    private final TimetableSourceService files;
    private final UserService users;
    private final JsonMapper json;
    private final ScheduleEventRepository scheduleEvents;
    public TimetableWorkService(TimetableJobService jobs, TimetableRepository timetables,
            TimetableSourceService files, UserService users, JsonMapper json, ScheduleEventRepository scheduleEvents) {
        this.jobs = jobs; this.timetables = timetables; this.files = files; this.users = users; this.json = json; this.scheduleEvents = scheduleEvents;
    }
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<TimetableSourceService.Source> claim(long jobId) {
        var claim = jobs.claim(jobId);
        if (claim.isEmpty()) return Optional.empty();
        var owner = claim.get();
        var timetable = timetables.findByIdAndUserId(owner.timetableId(), owner.userId()).orElseThrow();
        if (timetable.state() != Timetable.State.DRAFT || timetable.sourceFileId() == null) throw new IllegalStateException();
        return Optional.of(files.describe(owner.userId(), timetable.sourceFileId()));
    }
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void complete(long jobId, List<Event> events) {
        var claim = jobs.running(jobId);
        if (claim.isEmpty()) return;
        var owner = claim.get();
        users.requireActive(owner.userId());
        var timetable = timetables.lockByIdAndUserId(owner.timetableId(), owner.userId()).orElseThrow();
        if (timetable.state() != Timetable.State.DRAFT) throw new IllegalStateException();
        var validated = TimetableDrafts.validate(events);
        scheduleEvents.saveAllAndFlush(validated.stream().map(event -> ScheduleEvent.draftClass(owner.userId(), owner.timetableId(), event)).toList());
        timetable.storeDraft(json.writeValueAsString(Map.of("events", validated)));
        timetables.flush();
        jobs.succeed(jobId);
    }
}
