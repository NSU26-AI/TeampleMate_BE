package com.teamplemate.job.entity;

import com.teamplemate.shared.entity.BaseEntity;
import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "jobs")
public class AsyncJob extends BaseEntity {
    public enum Kind { TIMETABLE_PARSE, ASSIGNMENT_PARSE, PLAN, MEETING_PROCESS, REPORT_PDF }
    public enum Status { QUEUED, RUNNING, SUCCEEDED, FAILED }
    @Column(name = "owner_user_id", nullable = false) private long ownerUserId;
    @Column(name = "room_id") private Long roomId;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 30) private Kind kind;
    @Column(name = "resource_id") private Long resourceId;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private Status status;
    @Column(length = 30) private String stage;
    @Column(nullable = false) private int attempt;
    @Column(name = "error_code", length = 80) private String errorCode;
    @Column(name = "started_at") private Instant startedAt;
    @Column(name = "finished_at") private Instant finishedAt;

    protected AsyncJob() { }

    public static AsyncJob timetable(long ownerUserId, long timetableId) {
        if (ownerUserId <= 0 || timetableId <= 0) throw new IllegalArgumentException("양수 ID가 필요합니다.");
        var job = new AsyncJob();
        job.ownerUserId = ownerUserId;
        job.kind = Kind.TIMETABLE_PARSE;
        job.resourceId = timetableId;
        job.status = Status.QUEUED;
        return job;
    }

    public long ownerUserId() { return ownerUserId; }
    public boolean begin(Instant now) {
        if (status != Status.QUEUED) return false;
        status = Status.RUNNING;
        stage = "EXTRACT";
        startedAt = now;
        return true;
    }
    public void succeed(Instant now) {
        if (status != Status.RUNNING) return;
        status = Status.SUCCEEDED;
        errorCode = null;
        finishedAt = now;
    }
    public void fail(String code, Instant now) {
        if (status != Status.QUEUED && status != Status.RUNNING) return;
        status = Status.FAILED;
        errorCode = code;
        finishedAt = now;
    }
    public Kind kind() { return kind; }
    public Long roomId() { return roomId; }
    public Long resourceId() { return resourceId; }
    public Status status() { return status; }
    public String stage() { return stage; }
    public String errorCode() { return errorCode; }
}
