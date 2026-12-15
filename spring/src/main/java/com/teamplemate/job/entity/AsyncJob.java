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

    /**
     * 팀 회의 정리 작업(MEETING_PROCESS). 이슈 #109로 추가했다. 시간표 작업과 달리 room_id가 필수다(jobs 테이블 CHECK).
     * resource_id에는 회의 ID를 둔다.
     */
    public static AsyncJob meeting(long ownerUserId, long roomId, long meetingId) {
        if (ownerUserId <= 0 || roomId <= 0 || meetingId <= 0) throw new IllegalArgumentException("양수 ID가 필요합니다.");
        var job = new AsyncJob();
        job.ownerUserId = ownerUserId;
        job.roomId = roomId;
        job.kind = Kind.MEETING_PROCESS;
        job.resourceId = meetingId;
        job.status = Status.QUEUED;
        return job;
    }

    public static AsyncJob assignment(long ownerUserId, long roomId, long assignmentId) {
        if (ownerUserId <= 0 || roomId <= 0 || assignmentId <= 0) throw new IllegalArgumentException("양수 ID가 필요합니다.");
        var job = new AsyncJob();
        job.ownerUserId = ownerUserId;
        job.roomId = roomId;
        job.kind = Kind.ASSIGNMENT_PARSE;
        job.resourceId = assignmentId;
        job.status = Status.QUEUED;
        return job;
    }

    /**
     * 회의 정리 작업의 단계를 표시한다(CONVERT, STT, EXTRACT, ASSIGN). 처음 부르면 QUEUED에서 RUNNING으로 바뀐다.
     * 이미 끝난 작업(SUCCEEDED, FAILED)은 바꾸지 않는다. begin은 단계를 EXTRACT로 고정해서 쓰지 않는다.
     */
    public void moveTo(String stage, Instant now) {
        if (status == Status.QUEUED) {
            status = Status.RUNNING;
            startedAt = now;
        }
        if (status == Status.RUNNING) {
            this.stage = stage;
        }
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
