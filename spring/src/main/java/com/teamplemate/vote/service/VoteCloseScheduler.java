/*
 * 1분마다 마감 시각이 지난 투표를 처리한다. 설정 teamplemate.vote.close-cron=- 이면 돌지 않는다(테스트).
 *
 * 누가 부르나: Spring 스케줄러. 무엇을 부르나: VoteCloser.
 */
package com.teamplemate.vote.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
public class VoteCloseScheduler {

    private static final Logger log = LoggerFactory.getLogger(VoteCloseScheduler.class);

    private final VoteCloser closer;

    public VoteCloseScheduler(VoteCloser closer) {
        this.closer = closer;
    }

    @Scheduled(cron = "${teamplemate.vote.close-cron:0 * * * * *}")
    public void run() {
        try {
            closer.processAll();
        } catch (RuntimeException e) {
            log.warn("투표 마감 처리 대상 조회 실패: 예외={}", e.getClass().getName());
        }
    }
}
