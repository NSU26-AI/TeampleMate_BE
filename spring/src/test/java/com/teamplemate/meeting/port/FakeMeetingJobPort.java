/*
 * 테스트용 MeetingJobPort. jobs 테이블(팀원 PR #78) 없이 작업의 상태, 단계, 오류 코드를 메모리에 기록한다.
 * 비동기 파이프라인이 다른 스레드에서 부르므로 스레드 안전하게 만든다.
 * 상태 흐름은 실제 jobs와 같다: QUEUED -> (advance) RUNNING -> SUCCEEDED 또는 FAILED.
 */
package com.teamplemate.meeting.port;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

public final class FakeMeetingJobPort implements MeetingJobPort {

    /** 기록된 작업 하나. 단계는 advance가 불린 순서대로 쌓인다. */
    public static final class Job {
        public final long id;
        public final long ownerUserId;
        public final long roomId;
        public final long meetingId;
        public volatile String status = "QUEUED";
        public volatile String errorCode;
        public final List<String> stages = new CopyOnWriteArrayList<>();

        Job(long id, long ownerUserId, long roomId, long meetingId) {
            this.id = id;
            this.ownerUserId = ownerUserId;
            this.roomId = roomId;
            this.meetingId = meetingId;
        }

        public boolean finished() {
            return status.equals("SUCCEEDED") || status.equals("FAILED");
        }
    }

    private final Map<Long, Job> jobs = new ConcurrentHashMap<>();
    private final AtomicLong sequence = new AtomicLong();

    @Override
    public long create(long ownerUserId, long roomId, long meetingId) {
        long id = sequence.incrementAndGet();
        jobs.put(id, new Job(id, ownerUserId, roomId, meetingId));
        return id;
    }

    @Override
    public void advance(long jobId, String stage) {
        Job job = jobs.get(jobId);
        job.status = "RUNNING";
        job.stages.add(stage);
    }

    @Override
    public void succeed(long jobId) {
        jobs.get(jobId).status = "SUCCEEDED";
    }

    @Override
    public void fail(long jobId, String errorCode) {
        Job job = jobs.get(jobId);
        job.status = "FAILED";
        job.errorCode = errorCode;
    }

    public Job job(long jobId) {
        return jobs.get(jobId);
    }

    public List<Job> all() {
        return new ArrayList<>(jobs.values());
    }

    /** 모든 기록을 지운다. 컨텍스트를 함께 쓰는 테스트가 앞 테스트의 영향을 받지 않게 한다. */
    public void clear() {
        jobs.clear();
    }
}
