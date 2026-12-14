/*
 * 정기 점검(HOURLY) 실행 생성기(이슈 #34 작업 7). 매 정각, 활성 방마다 실행을 하나 만든다.
 *
 * 누가 부르나: Spring 스케줄러(@Scheduled). 테스트는 runHourly()를 직접 부른다.
 * 무엇을 부르나: ActiveRoomPort(A 소유, 활성 방), RoomClockPort(방 시계), AgentRunService.start.
 * 키 = 방 시계 기준 정각의 ISO 문자열. 같은 정각의 재호출은 start의 멱등으로 실행이 늘지 않는다.
 *
 * 설정 teamplemate.agent.scheduling-enabled=false이면 Bean이 없어 스케줄도 등록되지 않는다(기본 true).
 * @EnableScheduling을 여기에 두어, 꺼진 환경에서는 스케줄링 인프라도 켜지지 않는다.
 * 방 목록 조회의 실패는 그 회차를 건너뛰고, 방마다의 예외는 격리한다. 로그에는 roomId와 예외 클래스 이름만 남긴다(메시지·스택에 민감 정보가 섞일 수 있다).
 */
package com.teamplemate.agentrun.service;

import com.teamplemate.shared.port.ActiveRoomPort;
import com.teamplemate.shared.port.RoomClockPort;
import java.time.temporal.ChronoUnit;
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
public class HourlyRunScheduler {

    private static final Logger log = LoggerFactory.getLogger(HourlyRunScheduler.class);

    private final ActiveRoomPort activeRooms;
    private final RoomClockPort clock;
    private final AgentRunService runs;

    public HourlyRunScheduler(ActiveRoomPort activeRooms, RoomClockPort clock, AgentRunService runs) {
        this.activeRooms = activeRooms;
        this.clock = clock;
        this.runs = runs;
    }

    /** 매 정각(초 0, 분 0)에 돈다. 활성 방마다 HOURLY 실행을 만든다. 예외를 밖으로 던지지 않는다. */
    @Scheduled(cron = "0 0 * * * *")
    public void runHourly() {
        List<Long> roomIds;
        try {
            roomIds = activeRooms.activeRoomIds();
        } catch (RuntimeException e) {
            // 목록을 못 읽으면 이번 회차는 건너뛰고 다음 정각에 다시 시도한다
            log.warn("정기 점검 대상 방 조회 실패: 예외={}", e.getClass().getName());
            return;
        }
        for (long roomId : roomIds) {
            try {
                String key = clock.roomNow(roomId).truncatedTo(ChronoUnit.HOURS).toString();
                runs.start(roomId, TriggerType.HOURLY, key);
            } catch (RuntimeException e) {
                // 한 방의 실패가 다른 방의 점검을 막지 않게 한다
                log.warn("정기 점검 실행 생성 실패: roomId={}, 예외={}", roomId, e.getClass().getName());
            }
        }
    }
}
