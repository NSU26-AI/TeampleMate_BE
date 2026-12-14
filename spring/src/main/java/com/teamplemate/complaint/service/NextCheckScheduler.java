/*
 * 근거를 확인하지 못한 고충을 다시 볼 시각을 정한다. A105 답장과 A106 근거 부족이 같은 값을 쓰도록 한곳에 둔다.
 *
 * 누가 부르나: PrivateReplyService, RuleProposalService.
 * 무엇을 부르나: 방 시계(RoomClockPort), 방 설정(RoomSettingsPort), BatchTimePolicy.
 */
package com.teamplemate.complaint.service;

import com.teamplemate.complaint.port.RoomSettingsPort;
import com.teamplemate.shared.port.RoomClockPort;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import org.springframework.stereotype.Component;

@Component
public class NextCheckScheduler {

    private final RoomClockPort clock;
    private final RoomSettingsPort settings;
    private final BatchTimePolicy batchTimes;

    public NextCheckScheduler(RoomClockPort clock, RoomSettingsPort settings, BatchTimePolicy batchTimes) {
        this.clock = clock;
        this.settings = settings;
        this.batchTimes = batchTimes;
    }

    /** 방 현지 날짜로 내일의 배치 시각. 오늘의 배치 시각이 아직 남아 있어도 내일이다(하루 뒤에 다시 본다). */
    public Instant nextCheckAt(long roomId) {
        ZoneId zone = clock.roomZone(roomId);
        LocalDate tomorrow = LocalDate.ofInstant(clock.roomNow(roomId), zone).plusDays(1);
        return batchTimes.firstBatchAtOrAfter(tomorrow.atStartOfDay(zone).toInstant(),
                settings.complaintBatchTime(roomId), zone);
    }
}
