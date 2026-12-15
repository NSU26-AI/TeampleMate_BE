/*
 * 회의 동의·출석 외부 API(A045 현황, A046 녹음 동의, A047 본인 참석 체크).
 *
 * 누가 부르나: 모바일 PWA.
 * 무엇을 부르나: CurrentMemberPort로 방 구성원인지 확인한 뒤 ParticipantService를 부른다.
 * "me"는 요청자 본인이다. 참석 예정자인지는 service가 확인한다(아니면 403).
 */
package com.teamplemate.meeting.controller;

import com.teamplemate.meeting.dto.Consent;
import com.teamplemate.meeting.dto.Participant;
import com.teamplemate.meeting.service.ParticipantService;
import com.teamplemate.shared.port.CurrentMemberPort;
import java.util.List;
import tools.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}/meetings/{meetingId}/participants")
public class ParticipantController {

    private final CurrentMemberPort currentMember;
    private final ParticipantService participants;

    public ParticipantController(CurrentMemberPort currentMember, ParticipantService participants) {
        this.currentMember = currentMember;
        this.participants = participants;
    }

    /** A045. */
    @GetMapping
    public List<Participant> list(@PathVariable long roomId, @PathVariable long meetingId) {
        currentMember.require(roomId);
        return participants.list(roomId, meetingId);
    }

    /** A046. */
    @PutMapping("/me/recording-consent")
    public Participant consent(@PathVariable long roomId, @PathVariable long meetingId,
            @RequestBody JsonNode request) {
        // 방 구성원 확인이 본문 검증보다 먼저다. 비구성원은 본문이 틀려도 400이 아니라 403을 받는다
        long memberId = currentMember.require(roomId).memberId();
        Consent.requireTrue(request);
        return participants.consent(roomId, meetingId, memberId);
    }

    /** A047. 본문이 없다. 도착 시각은 서버가 정한다. */
    @PutMapping("/me/attendance")
    public Participant attend(@PathVariable long roomId, @PathVariable long meetingId) {
        return participants.attend(roomId, meetingId, currentMember.require(roomId).memberId());
    }
}
