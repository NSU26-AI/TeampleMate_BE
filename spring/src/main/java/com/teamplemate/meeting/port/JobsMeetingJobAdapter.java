/*
 * 회의 정리 작업 어댑터: MeetingJobPort의 실제 구현(이슈 #109).
 *
 * 누가 부르나: RecordingProcessService(작업 만들기), RecordingPipeline(단계 표시, 성공, 실패).
 * 무엇을 부르나: job/service/MeetingJobService에 그대로 위임한다. jobs 테이블은 그쪽이 다룬다.
 *
 * 트랜잭션 계약(create는 호출자 트랜잭션 참여, 나머지는 REQUIRES_NEW)은 MeetingJobService가 지킨다.
 * 여기에 @Transactional을 또 붙이면 프록시가 중첩되어 전파 방식이 바뀔 수 있어 붙이지 않는다.
 * 이 빈이 있으면 MeetingJobConfig의 임시 빈(UnavailableMeetingJobAdapter)은 만들어지지 않는다.
 */
package com.teamplemate.meeting.port;

import com.teamplemate.job.service.MeetingJobService;
import org.springframework.stereotype.Component;

@Component
public class JobsMeetingJobAdapter implements MeetingJobPort {

    private final MeetingJobService jobs;

    public JobsMeetingJobAdapter(MeetingJobService jobs) {
        this.jobs = jobs;
    }

    @Override
    public long create(long ownerUserId, long roomId, long meetingId) {
        return jobs.create(ownerUserId, roomId, meetingId);
    }

    @Override
    public void advance(long jobId, String stage) {
        jobs.advance(jobId, stage);
    }

    @Override
    public void succeed(long jobId) {
        jobs.succeed(jobId);
    }

    @Override
    public void fail(long jobId, String errorCode) {
        jobs.fail(jobId, errorCode);
    }
}
