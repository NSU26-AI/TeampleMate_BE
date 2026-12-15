/*
 * 회의 외부 API. 지금은 A044(안건 수정, OWNER)만 연다.
 *
 * 누가 부르나: 모바일 PWA.
 * 무엇을 부르나: CurrentMemberPort로 방 구성원인지 확인한 뒤 AgendaService를 부른다.
 * 오류 응답은 BApiExceptionHandler가 만든다.
 */
package com.teamplemate.meeting.controller;

import com.teamplemate.meeting.dto.AgendaPatch;
import com.teamplemate.meeting.dto.MeetingResponse;
import com.teamplemate.meeting.service.AgendaService;
import com.teamplemate.shared.port.CurrentMemberPort;
import jakarta.validation.Valid;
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

    public MeetingController(CurrentMemberPort currentMember, AgendaService agenda) {
        this.currentMember = currentMember;
        this.agenda = agenda;
    }

    /** A044. */
    @PutMapping("/{meetingId}/agenda")
    public MeetingResponse replaceAgenda(@PathVariable long roomId, @PathVariable long meetingId,
            @RequestBody @Valid AgendaPatch request) {
        return agenda.replace(roomId, meetingId, currentMember.require(roomId), request);
    }
}
