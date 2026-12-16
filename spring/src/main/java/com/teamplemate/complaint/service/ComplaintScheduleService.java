/*
 * 방의 "다음 고충 처리 시각" 계산(데모 "다음 상황으로", 이슈 #149).
 *
 * 누가 부르나: agentrun의 DemoNextCandidates.
 * 무엇을 부르나: BatchTimePolicy, 방 설정·시계 포트. 고충 저장소는 읽지 않는다.
 *
 * 익명성(PRD·CLAUDE.md 7절): 방장이 "고충이 있다"는 사실을 알면 안 된다. 그래서 고충이 있든 없든 항상 같은 값
 * (now 이후 첫 처리 시각)을 돌려준다. 고충 유무에 따라 후보가 생기거나 사라지면 /demo/next 응답이 달라져
 * 존재가 드러난다. 승인 만료(expiresAt)도 후보로 쓰지 않는다. 만료 처리는 이동 중 지나는 시각마다 도는
 * ComplaintBatchService.process가 이미 한다.
 */
package com.teamplemate.complaint.service;

import com.teamplemate.complaint.port.RoomSettingsPort;
import com.teamplemate.shared.port.RoomClockPort;
import java.time.Instant;
import org.springframework.stereotype.Service;

@Service
public class ComplaintScheduleService {

    private final BatchTimePolicy batchTimes;
    private final RoomSettingsPort settings;
    private final RoomClockPort clock;

    public ComplaintScheduleService(BatchTimePolicy batchTimes, RoomSettingsPort settings, RoomClockPort clock) {
        this.batchTimes = batchTimes;
        this.settings = settings;
        this.clock = clock;
    }

    /**
     * @param now 방의 현재 시각
     * @return now 다음(같은 시각 제외) 첫 고충 처리 시각. 방 현지 시간대 기준이다
     */
    public Instant nextBatchAfter(long roomId, Instant now) {
        // now와 같은 시각의 처리는 이미 지난 것이므로 1ms 뒤부터 센다
        return batchTimes.firstBatchAtOrAfter(now.plusMillis(1), settings.complaintBatchTime(roomId),
                clock.roomZone(roomId));
    }
}
