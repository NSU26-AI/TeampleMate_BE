/*
 * 동의·출석(A045~A047). 회의 참석 예정자의 녹음 동의, 본인 출석 체크, 현황 조회를 맡는다.
 *
 * 누가 부르나: ParticipantController.
 * 무엇을 쓰나: meeting 저장소와 RoomClockPort(방 기준 현재 시각, 데모 시간 이동 반영).
 *
 * 시각은 서버가 정한다. 클라이언트가 도착 시각을 보낼 수 없으므로 출석 시각을 속일 수 없다.
 */
package com.teamplemate.meeting.service;

import com.teamplemate.meeting.dto.Participant;
import com.teamplemate.meeting.entity.Meeting;
import com.teamplemate.meeting.entity.MeetingParticipant;
import com.teamplemate.meeting.entity.MeetingStatus;
import com.teamplemate.meeting.repository.MeetingParticipantRepository;
import com.teamplemate.meeting.repository.MeetingRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.RoomClockPort;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ParticipantService {

    /**
     * 지각 기준(분). 회의 시작 시각부터 이 시간 안에 도착하면 ON_TIME, 넘으면 LATE다.
     * 문서에 정해진 값이 없어 새로 정했다. 시작 정각에 맞춰 들어오려다 몇 분 늦는 일을 지각으로 몰지 않고,
     * 그렇다고 회의가 한참 진행된 뒤의 도착을 정시로 보지도 않는 선으로 5분을 골랐다.
     * 정각은 안쪽이다: 시작+5분 정각은 ON_TIME, 종료 정각(now == endsAt)은 아직 PENDING이고 그 뒤부터 UNKNOWN이다.
     */
    static final long LATE_GRACE_MINUTES = 5;

    private final MeetingRepository meetings;
    private final MeetingParticipantRepository participants;
    private final RoomClockPort clock;

    public ParticipantService(MeetingRepository meetings, MeetingParticipantRepository participants,
            RoomClockPort clock) {
        this.meetings = meetings;
        this.participants = participants;
        this.clock = clock;
    }

    /** A045. 방 구성원이면 누구나 본다. @throws ApiException RESOURCE_NOT_FOUND(이 방의 회의가 아님) */
    @Transactional(readOnly = true)
    public List<Participant> list(long roomId, long meetingId) {
        Meeting meeting = findMeeting(roomId, meetingId);
        Instant now = clock.roomNow(roomId);
        return participants.findByMeetingIdOrderById(meetingId).stream()
                .map(p -> Participant.of(p, statusOf(meeting, p, now))).toList();
    }

    /**
     * A046. 본인의 녹음 동의를 기록한다. 이미 동의했으면 처음 시각을 지킨다.
     *
     * @throws ApiException RESOURCE_NOT_FOUND(이 방의 회의가 아님), INVALID_STATE(취소된 회의),
     *                      FORBIDDEN(참석 예정자가 아님)
     */
    @Transactional
    public Participant consent(long roomId, long meetingId, long memberId) {
        Meeting meeting = findMeeting(roomId, meetingId);
        Instant now = clock.roomNow(roomId);
        requireOpen(meeting);
        findSelf(meetingId, memberId);
        // 조건부 UPDATE라 동시에 와도 먼저 저장된 동의 시각이 유지된다. 이어서 다시 읽어 응답한다
        participants.markConsentIfAbsent(meetingId, memberId, now);
        MeetingParticipant me = findSelf(meetingId, memberId);
        return Participant.of(me, statusOf(meeting, me, now));
    }

    /**
     * A047. 본인의 참석을 체크한다. 도착 시각은 첫 호출 때 서버(방 기준) 시각으로 저장하고, 반복 호출은 바꾸지 않는다.
     *
     * @throws ApiException RESOURCE_NOT_FOUND(이 방의 회의가 아님), INVALID_STATE(취소된 회의),
     *                      FORBIDDEN(참석 예정자가 아님)
     */
    @Transactional
    public Participant attend(long roomId, long meetingId, long memberId) {
        Meeting meeting = findMeeting(roomId, meetingId);
        Instant now = clock.roomNow(roomId);
        requireOpen(meeting);
        findSelf(meetingId, memberId);
        // 조건부 UPDATE라 동시에 와도 먼저 저장된 도착 시각이 유지된다. 이어서 다시 읽어 응답한다
        participants.markArrivedIfAbsent(meetingId, memberId, now);
        MeetingParticipant me = findSelf(meetingId, memberId);
        return Participant.of(me, statusOf(meeting, me, now));
    }

    // 취소된 회의에는 동의도 출석도 받지 않는다. 문서에 규칙이 없어 정한 값이다(보고서에 기록)
    private static void requireOpen(Meeting meeting) {
        if (meeting.getStatus() == MeetingStatus.CANCELLED) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
    }

    private Meeting findMeeting(long roomId, long meetingId) {
        return meetings.findByIdAndRoomId(meetingId, roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
    }

    // 참석 예정자가 아닌 방 구성원은 존재를 숨길 이유가 없는 공개 회의 정보이므로 404가 아니라 403이다
    private MeetingParticipant findSelf(long meetingId, long memberId) {
        return participants.findByMeetingIdAndMemberId(meetingId, memberId)
                .orElseThrow(() -> new ApiException(ErrorCode.FORBIDDEN));
    }

    /**
     * 출석 상태 판정.
     * 경계는 정각을 안쪽으로 본다. 시작+5분 정각까지는 ON_TIME(1초라도 넘으면 LATE),
     * 종료 정각(now == endsAt)은 아직 PENDING이고 그보다 늦으면 UNKNOWN이다.
     * 도착했으면 시작+유예 이내는 ON_TIME, 넘으면 LATE. 도착 전이면 회의 종료 전까지 PENDING,
     * 종료 뒤에도 체크하지 않았으면 도착 여부를 알 수 없으므로 UNKNOWN이다.
     */
    private static String statusOf(Meeting meeting, MeetingParticipant participant, Instant now) {
        Instant arrivedAt = participant.getArrivedAt();
        if (arrivedAt != null) {
            Instant deadline = meeting.getStartsAt().plus(Duration.ofMinutes(LATE_GRACE_MINUTES));
            return arrivedAt.isAfter(deadline) ? "LATE" : "ON_TIME";
        }
        return now.isAfter(meeting.getEndsAt()) ? "UNKNOWN" : "PENDING";
    }
}
