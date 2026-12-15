/*
 * 회의 외부 API. A041(시간 투표 생성), A042(확정), A043(캘린더), A044(안건 수정)를 연다.
 *
 * 누가 부르나: 모바일 PWA.
 * 무엇을 부르나: CurrentMemberPort로 방 구성원인지 확인한 뒤 회의 서비스를 부른다.
 * 오류 응답은 BApiExceptionHandler가 만든다.
 */
package com.teamplemate.meeting.controller;

import com.teamplemate.meeting.dto.AgendaPatch;
import com.teamplemate.meeting.dto.MeetingConfirm;
import com.teamplemate.meeting.dto.MeetingResponse;
import com.teamplemate.meeting.dto.MeetingVoteInput;
import com.teamplemate.meeting.service.AgendaService;
import com.teamplemate.meeting.service.CalendarService;
import com.teamplemate.meeting.service.MeetingConfirmService;
import com.teamplemate.meeting.service.MeetingTimeVoteService;
import com.teamplemate.shared.dto.VoteResponse;
import com.teamplemate.shared.port.CurrentMemberPort;
import jakarta.validation.Valid;
import java.nio.charset.StandardCharsets;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}/meetings")
public class MeetingController {

    private final CurrentMemberPort currentMember;
    private final AgendaService agenda;
    private final MeetingTimeVoteService timeVotes;
    private final MeetingConfirmService confirmations;
    private final CalendarService calendars;

    public MeetingController(CurrentMemberPort currentMember, AgendaService agenda, MeetingTimeVoteService timeVotes,
            MeetingConfirmService confirmations, CalendarService calendars) {
        this.currentMember = currentMember;
        this.agenda = agenda;
        this.timeVotes = timeVotes;
        this.confirmations = confirmations;
        this.calendars = calendars;
    }

    /** A041. 성공은 201 Vote다. */
    @PostMapping("/{meetingId}/time-votes")
    public ResponseEntity<VoteResponse> createTimeVote(@PathVariable long roomId, @PathVariable long meetingId,
            @RequestHeader("Idempotency-Key") String key, @RequestBody @Valid MeetingVoteInput request) {
        return ResponseEntity.status(201)
                .body(timeVotes.create(roomId, meetingId, currentMember.require(roomId), key, request));
    }

    /** A042. 방장 여부는 서비스가 검사한다. */
    @PutMapping("/{meetingId}/confirmation")
    public MeetingResponse confirm(@PathVariable long roomId, @PathVariable long meetingId,
            @RequestHeader("Idempotency-Key") String key, @RequestBody @Valid MeetingConfirm request) {
        return confirmations.confirm(roomId, meetingId, currentMember.require(roomId), key, request);
    }

    /** A043. text/calendar 파일을 내려준다(다운로드용 첨부). */
    @GetMapping("/{meetingId}/calendar")
    public ResponseEntity<byte[]> calendar(@PathVariable long roomId, @PathVariable long meetingId) {
        currentMember.require(roomId);
        byte[] body = calendars.render(roomId, meetingId).getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .contentType(new MediaType("text", "calendar", StandardCharsets.UTF_8))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename("meeting-" + meetingId + ".ics").build().toString())
                .body(body);
    }

    /** A044. */
    @PutMapping("/{meetingId}/agenda")
    public MeetingResponse replaceAgenda(@PathVariable long roomId, @PathVariable long meetingId,
            @RequestBody @Valid AgendaPatch request) {
        return agenda.replace(roomId, meetingId, currentMember.require(roomId), request);
    }
}
