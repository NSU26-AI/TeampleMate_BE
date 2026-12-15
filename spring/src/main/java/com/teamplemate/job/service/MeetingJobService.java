/*
 * 팀 회의 정리 작업(MEETING_PROCESS)의 생성과 상태 기록(이슈 #109로 추가).
 *
 * 누가 부르나: meeting/port의 JobsMeetingJobAdapter(B의 MeetingJobPort 구현).
 * 무엇을 부르나: JobRepository. 시간표 작업은 TimetableJobService가 맡고, 이 클래스는 회의 작업만 다룬다.
 *
 * 트랜잭션은 MeetingJobPort 계약을 따른다.
 *  - create: 호출자 트랜잭션에 참여한다(REQUIRED). 회의가 PROCESSING으로 바뀌는 것, 멱등 기록과 한 묶음으로 커밋돼야
 *    "작업만 남고 회의는 그대로"인 상태가 생기지 않는다.
 *  - advance, succeed, fail: 항상 새 트랜잭션(REQUIRES_NEW). 비동기 스레드나 이미 끝난 트랜잭션의 afterCommit에서 불러도
 *    기록이 남아야 한다.
 */
package com.teamplemate.job.service;

import com.teamplemate.job.entity.AsyncJob;
import com.teamplemate.job.repository.JobRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.time.Clock;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MeetingJobService {

    // 사용자에게 보여도 되는 오류 코드. 그 밖의 값(프롬프트, 스택 조각 등)은 INTERNAL_ERROR로 바꾼다(A010: 원시 오류 반환 금지)
    private static final Set<String> ERRORS = Set.of("EXTRACTION_FAILED", "NO_VALID_CONTENT", "DEPENDENCY_UNAVAILABLE",
            "INVALID_STATE", "INTERNAL_ERROR");

    private final JobRepository jobs;
    private final Clock clock;

    public MeetingJobService(JobRepository jobs, Clock clock) {
        this.jobs = jobs;
        this.clock = clock;
    }

    /** @return 새 작업 ID. QUEUED 상태다. saveAndFlush라 ID가 바로 정해진다 */
    @Transactional(propagation = Propagation.REQUIRED)
    public long create(long ownerUserId, long roomId, long meetingId) {
        return jobs.saveAndFlush(AsyncJob.meeting(ownerUserId, roomId, meetingId)).getId();
    }

    /** 단계를 표시하고 RUNNING으로 둔다. 작업이 없거나 회의 작업이 아니면 RESOURCE_NOT_FOUND. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void advance(long jobId, String stage) {
        meetingJob(jobId).moveTo(stage, clock.instant());
    }

    /** SUCCEEDED로 닫는다. 이미 끝났으면 바꾸지 않는다(AsyncJob.succeed가 RUNNING일 때만 처리한다). */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void succeed(long jobId) {
        meetingJob(jobId).succeed(clock.instant());
    }

    /** FAILED로 닫는다. 공개 가능한 코드가 아니면 INTERNAL_ERROR로 바꿔 저장한다. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void fail(long jobId, String errorCode) {
        String safe = errorCode != null && ERRORS.contains(errorCode) ? errorCode : "INTERNAL_ERROR";
        meetingJob(jobId).fail(safe, clock.instant());
    }

    // 행 잠금으로 읽는다. 낡은 정리 실행이 다시 도는 경우 등 같은 작업을 동시에 쓰는 경쟁을 막는다
    private AsyncJob meetingJob(long jobId) {
        return jobs.lockById(jobId)
                .filter(job -> job.kind() == AsyncJob.Kind.MEETING_PROCESS)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
    }
}
