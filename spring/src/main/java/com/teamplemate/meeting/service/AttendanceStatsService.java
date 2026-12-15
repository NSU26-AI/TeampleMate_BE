/*
 * 출석 통계 유스케이스(A097 get_attendance_stats). 숫자는 모두 Spring이 계산한다(LLM 숫자는 저장하지 않는다).
 *
 * 누가 부르나: AttendanceStatsToolController. 무엇을 부르나: AttendanceRecordService(판정), MeetingRepository(회의 수).
 * 방 전체 합계만 만들고 팀원별 수치는 만들지 않는다. 팀원별 수치가 팀 메시지로 나가면 개인 비교가 되기 때문이다.
 */
package com.teamplemate.meeting.service;

import com.teamplemate.meeting.dto.AttendanceStats;
import com.teamplemate.meeting.entity.MeetingStatus;
import com.teamplemate.meeting.repository.MeetingRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AttendanceStatsService {

    private final MeetingRepository meetings;
    private final AttendanceRecordService records;

    public AttendanceStatsService(MeetingRepository meetings, AttendanceRecordService records) {
        this.meetings = meetings;
        this.records = records;
    }

    /**
     * @param from 기간 시작(포함)
     * @param to   기간 끝(포함). from보다 앞서면 400이다
     * @throws ApiException INVALID_FIELD_COMBINATION: from이 to보다 늦음
     */
    @Transactional(readOnly = true)
    public AttendanceStats stats(long roomId, Instant from, Instant to) {
        if (from.isAfter(to)) {
            throw new ApiException(ErrorCode.INVALID_FIELD_COMBINATION);
        }
        // 참석자가 없는 완료 회의도 회의 수에는 들어가므로 회의를 따로 센다
        int meetingCount = meetings.findByRoomIdAndStatusAndEndsAtBetween(roomId, MeetingStatus.COMPLETED, from, to)
                .size();
        List<AttendanceRecordService.Entry> entries = records.endedBetween(roomId, from, to);

        int observed = (int) entries.stream().filter(AttendanceRecordService.Entry::observed).count();
        int unknown = entries.size() - observed;
        int late = (int) entries.stream().filter(AttendanceRecordService.Entry::late).count();
        return new AttendanceStats(meetingCount, observed, unknown, late, averageDelayMinutes(entries));
    }

    /**
     * 관측된 도착 중 시작 이후에 도착한 건의 지연(분) 평균을 소수 1자리로 반올림한다.
     * 시작 전에 도착한 건은 지연이 없으므로 평균에서 뺀다(0으로 끌어내리지 않는다). 대상이 없으면 0.0이다.
     */
    private static double averageDelayMinutes(List<AttendanceRecordService.Entry> entries) {
        List<Duration> delays = entries.stream()
                .filter(AttendanceRecordService.Entry::observed)
                .map(e -> Duration.between(e.startsAt(), e.arrivedAt()))
                .filter(d -> d.compareTo(Duration.ZERO) > 0)
                .toList();
        if (delays.isEmpty()) {
            return 0.0;
        }
        double totalSeconds = delays.stream().mapToLong(Duration::toSeconds).sum();
        double average = totalSeconds / delays.size() / 60.0;
        return BigDecimal.valueOf(average).setScale(1, RoundingMode.HALF_UP).doubleValue();
    }
}
