/*
 * 고충 배치를 1분마다 깨우는 스케줄러(이슈 #51). 방마다 처리 시각이 다르고 데모에서 시간을 옮길 수 있어,
 * 특정 시각에 예약하지 않고 자주 깨어나 "지난 처리 시각까지의 것"을 처리한다.
 *
 * 누가 부르나: Spring 스케줄러(@Scheduled). 테스트는 runBatch()를 직접 부른다.
 * 무엇을 부르나: ActiveRoomPort(A 소유, 활성 방), ComplaintBatchService.process.
 *
 * 설정 teamplemate.agent.scheduling-enabled=false이면 정기 점검(HourlyRunScheduler)처럼 Bean이 없다(기본 true).
 * 로그에는 roomId와 예외 클래스 이름만 남긴다. 예외 메시지·스택에는 고충 내용이 섞일 수 있다(CLAUDE.md 7절).
 */
package com.teamplemate.complaint.service;

import com.teamplemate.shared.port.ActiveRoomPort;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
@ConditionalOnProperty(name = "teamplemate.agent.scheduling-enabled", havingValue = "true", matchIfMissing = true)
public class ComplaintBatchScheduler {

    private static final Logger log = LoggerFactory.getLogger(ComplaintBatchScheduler.class);

    private final ActiveRoomPort activeRooms;
    private final ComplaintBatchService batch;

    public ComplaintBatchScheduler(ActiveRoomPort activeRooms, ComplaintBatchService batch) {
        this.activeRooms = activeRooms;
        this.batch = batch;
    }

    /**
     * 활성 방을 하나씩 처리한다. 예외를 밖으로 던지지 않는다.
     * fixedDelay는 앞 회차가 끝난 뒤 60초(60_000ms)를 쉬고 다시 시작하므로 회차끼리 겹치지 않는다.
     */
    @Scheduled(fixedDelay = 60_000)
    public void runBatch() {
        List<Long> roomIds;
        try {
            roomIds = activeRooms.activeRoomIds();
        } catch (RuntimeException e) {
            // 목록을 못 읽으면 이번 회차는 건너뛰고 다음 주기에 다시 시도한다
            log.warn("고충 배치 대상 방 조회 실패: 예외={}", e.getClass().getName());
            return;
        }
        for (long roomId : roomIds) {
            try {
                batch.process(roomId);
            } catch (RuntimeException e) {
                // 한 방의 실패가 다른 방의 처리를 막지 않게 한다
                log.warn("고충 배치 실패: roomId={}, 예외={}", roomId, e.getClass().getName());
            }
        }
    }
}
