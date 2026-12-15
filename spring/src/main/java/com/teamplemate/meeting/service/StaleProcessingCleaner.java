/*
 * 멈춘 녹음 정리(PROCESSING)를 정리한다. 서버 재시작이나 Error로 파이프라인이 끝까지 못 돌면 회의가 PROCESSING에 영구히 남아
 * 다시 정리도, 수동 회의록 입력도 못 하게 되므로(A048은 SCHEDULED만 받는다) 일정 시간이 지난 회의를 SCHEDULED로 되돌린다.
 *
 * 누가 부르나: 스프링 스케줄러(5분마다), 기동 직후 1회(ApplicationReadyEvent). 설정 teamplemate.meeting.stale-cron=- 이면 정기 실행을 끈다.
 * 무엇을 쓰나: MeetingRepository, Clock.
 *
 * 판정 기준: meetings에는 "정리 시작 시각" 컬럼이 없다. PROCESSING 동안에는 회의 행이 바뀌지 않으므로(시작 시 상태 전이가 마지막 변경)
 * updated_at(BaseEntity)을 시작 시각 대신 쓴다. 현재 시각은 데모 시간 이동과 무관한 "실제 경과"를 재야 하므로 방 시각이 아니라
 * 서버 Clock을 쓴다.
 *
 * 한계: 회의 -> 작업(jobs) 연결 컬럼이 없어 어떤 작업이 이 회의의 것인지 알 수 없다. 그래서 작업을 fail(MEETING_PROCESS_TIMEOUT)로
 * 닫지는 못하고 회의만 되돌린다. jobs 어댑터(#78)가 병합되면 resource_id=meetingId로 작업을 찾아 닫는 호출을 여기에 더해야 한다.
 */
package com.teamplemate.meeting.service;

import com.teamplemate.meeting.entity.Meeting;
import com.teamplemate.meeting.entity.MeetingStatus;
import com.teamplemate.meeting.repository.MeetingRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@EnableScheduling
public class StaleProcessingCleaner {

    private static final Logger log = LoggerFactory.getLogger(StaleProcessingCleaner.class);

    /** 이 시간보다 오래 PROCESSING이면 멈춘 것으로 본다. 전사 읽기 제한(15분)과 추출·저장 시간을 넉넉히 넘긴다. */
    static final long STALE_PROCESSING_MINUTES = 30;

    private final MeetingRepository meetings;
    private final Clock clock;
    private final TransactionTemplate transaction;

    public StaleProcessingCleaner(MeetingRepository meetings, Clock clock, PlatformTransactionManager manager) {
        this.meetings = meetings;
        this.clock = clock;
        this.transaction = new TransactionTemplate(manager);
    }

    /** 기동 직후 1회: 재시작 전에 멈춘 회의를 5분 기다리지 않고 바로 되돌린다. */
    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        runSafely();
    }

    @Scheduled(cron = "${teamplemate.meeting.stale-cron:0 */5 * * * *}")
    public void scheduled() {
        runSafely();
    }

    // 스케줄러 스레드에서 예외가 번지지 않게 한다(다음 주기에 다시 시도). 메시지에 회의 정보가 섞일 수 있어 클래스 이름만 남긴다
    private void runSafely() {
        try {
            recoverStale();
        } catch (RuntimeException e) {
            log.warn("멈춘 회의 정리 실패 error={}", e.getClass().getSimpleName());
        }
    }

    /**
     * 기준 시간을 넘긴 PROCESSING 회의를 SCHEDULED로 되돌린다. 회의마다 별도 트랜잭션이라 한 건의 충돌이 나머지를 막지 않는다.
     *
     * @return 되돌린 회의 수
     */
    public int recoverStale() {
        Instant cutoff = clock.instant().minus(Duration.ofMinutes(STALE_PROCESSING_MINUTES));
        int recovered = 0;
        for (Meeting stale : meetings.findByStatusAndUpdatedAtBefore(MeetingStatus.PROCESSING, cutoff)) {
            try {
                Boolean done = transaction.execute(status -> recover(stale.getId(), cutoff));
                if (Boolean.TRUE.equals(done)) {
                    recovered++;
                }
            } catch (RuntimeException e) {
                // 파이프라인이 동시에 끝냈다면 낙관적 락 충돌이 난다. 정상이므로 넘어간다
                log.info("멈춘 회의 복구 건너뜀 meetingId={} error={}", stale.getId(), e.getClass().getSimpleName());
            }
        }
        if (recovered > 0) {
            log.warn("멈춘 녹음 정리 회의를 SCHEDULED로 되돌림 count={}", recovered);
        }
        return recovered;
    }

    // 조회 뒤에 파이프라인이 끝냈거나 갱신했을 수 있어, 트랜잭션 안에서 다시 읽어 조건을 확인한다
    private boolean recover(long meetingId, Instant cutoff) {
        return meetings.findById(meetingId)
                .filter(m -> m.getStatus() == MeetingStatus.PROCESSING && m.getUpdatedAt().isBefore(cutoff))
                .map(m -> {
                    m.failProcessing();
                    return true;
                }).orElse(false);
    }
}
