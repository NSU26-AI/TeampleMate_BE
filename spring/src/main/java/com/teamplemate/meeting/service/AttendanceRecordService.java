/*
 * 회의 출석 기록을 읽어 "도착했나, 지각했나"를 판정하는 서비스. 출석 포트 어댑터와 출석 통계 도구가 함께 쓴다.
 *
 * 누가 부르나: meeting/port/AttendanceAdapter(complaint·report 포트 구현), AttendanceStatsService(A097).
 * 무엇을 부르나: MeetingRepository, MeetingParticipantRepository(meeting 도메인 안이라 직접 쓴다).
 *
 * 판정 규칙(ParticipantService와 같다):
 *  - 끝난(COMPLETED) 회의만 센다. 예정·진행·취소 회의는 출석 근거가 아니다.
 *  - arrivedAt이 있으면 도착을 관측한 것이고, 없으면 "관측 없음(미체크)"이다. 미체크는 결석이 아니라 모르는 것이다.
 *  - 지각 = arrivedAt > startsAt + LATE_GRACE_MINUTES. 정확히 5분은 지각이 아니다.
 */
package com.teamplemate.meeting.service;

import com.teamplemate.meeting.entity.Meeting;
import com.teamplemate.meeting.entity.MeetingParticipant;
import com.teamplemate.meeting.entity.MeetingStatus;
import com.teamplemate.meeting.repository.MeetingParticipantRepository;
import com.teamplemate.meeting.repository.MeetingRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AttendanceRecordService {

    /** 참석 예정자 한 명의 한 회의 기록. arrivedAt이 null이면 미체크(관측 없음)다. */
    public record Entry(long meetingId, long memberId, Instant startsAt, Instant arrivedAt) {

        public boolean observed() {
            return arrivedAt != null;
        }

        /** 관측된 도착이 시작+유예(5분)를 넘으면 지각. 정각은 지각이 아니다. */
        public boolean late() {
            return observed() && arrivedAt.isAfter(startsAt.plus(Duration.ofMinutes(
                    ParticipantService.LATE_GRACE_MINUTES)));
        }
    }

    private final MeetingRepository meetings;
    private final MeetingParticipantRepository participants;

    public AttendanceRecordService(MeetingRepository meetings, MeetingParticipantRepository participants) {
        this.meetings = meetings;
        this.participants = participants;
    }

    /** 종료 시각이 [from, to] 안(양 끝 포함)인 완료 회의의 참석 예정자별 기록. */
    @Transactional(readOnly = true)
    public List<Entry> endedBetween(long roomId, Instant from, Instant to) {
        return recordsOf(meetings.findByRoomIdAndStatusAndEndsAtBetween(roomId, MeetingStatus.COMPLETED, from, to));
    }

    /** 시작 시각이 since 이후(포함)인 완료 회의의 참석 예정자별 기록. */
    @Transactional(readOnly = true)
    public List<Entry> startedSince(long roomId, Instant since) {
        return recordsOf(meetings.findByRoomIdAndStatusAndStartsAtGreaterThanEqual(
                roomId, MeetingStatus.COMPLETED, since));
    }

    private List<Entry> recordsOf(List<Meeting> found) {
        if (found.isEmpty()) {
            return List.of();
        }
        Map<Long, Meeting> byId = found.stream().collect(Collectors.toMap(Meeting::getId, Function.identity()));
        return participants.findByMeetingIdIn(byId.keySet()).stream()
                // 확정된 일정이 아니면 startsAt이 없을 수 있다. 완료 회의는 항상 있지만 방어한다
                .filter(p -> byId.get(p.getMeetingId()).getStartsAt() != null)
                .map(p -> toRecord(byId.get(p.getMeetingId()), p))
                .toList();
    }

    private static Entry toRecord(Meeting meeting, MeetingParticipant p) {
        return new Entry(meeting.getId(), p.getMemberId(), meeting.getStartsAt(), p.getArrivedAt());
    }
}
