/*
 * 출석 포트의 실제 구현. complaint의 AttendancePort와 report의 MeetingAttendancePort를 한 클래스가 맡는다.
 * (두 포트는 소비자가 다르지만 같은 출석 기록을 읽으므로 meeting 도메인 안에 둔다.)
 *
 * 누가 부르나: ComplaintEvidenceService(지각 고충 근거), ReportService(기여 집계의 회의 참석).
 * 무엇을 부르나: AttendanceRecordService. 다른 도메인이 meeting repository를 직접 쓰지 않게 이 어댑터가 막아 준다.
 * 임시 Unavailable 어댑터(항상 503)를 대체한다. 기록이 정말 없으면 0/빈 목록이 맞고, 못 읽을 때만 예외다.
 */
package com.teamplemate.meeting.port;

import com.teamplemate.complaint.port.AttendancePort;
import com.teamplemate.meeting.service.AttendanceRecordService;
import com.teamplemate.report.port.AttendanceFact;
import com.teamplemate.report.port.MeetingAttendancePort;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class AttendanceAdapter implements AttendancePort, MeetingAttendancePort {

    private final AttendanceRecordService records;

    public AttendanceAdapter(AttendanceRecordService records) {
        this.records = records;
    }

    /** since 이후 시작한 완료 회의의 지각 건수 합. 방 전체 합계만 돌려주고 누가 늦었는지는 알리지 않는다. */
    @Override
    public int countLate(long roomId, Instant since) {
        return (int) records.startedSince(roomId, since).stream()
                .filter(AttendanceRecordService.Entry::late)
                .count();
    }

    /** [from, to] 안에 끝난 완료 회의의 참석 예정자별 도착 여부. 미체크는 arrived=false(관측 없음)다. */
    @Override
    public List<AttendanceFact> attendance(long roomId, Instant from, Instant to) {
        return records.endedBetween(roomId, from, to).stream()
                .map(r -> new AttendanceFact(r.meetingId(), r.memberId(), r.observed()))
                .toList();
    }
}
