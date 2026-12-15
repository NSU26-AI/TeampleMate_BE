/*
 * 회의록·전사·화자 외부 API(A049 조회, A050 수정, A052 전사 기록, A053 화자 매핑).
 *
 * 누가 부르나: 모바일 PWA.
 * 무엇을 부르나: CurrentMemberPort로 방 구성원인지 확인한 뒤 각 service를 부른다.
 * 실행 순서: 스프링의 본문 검증(@Valid)이 메서드 본문보다 먼저라 본문이 틀리면 400이고, 그 뒤에 방 구성원을 확인한다(403).
 */
package com.teamplemate.meeting.controller;

import com.teamplemate.meeting.dto.MinutesConfirm;
import com.teamplemate.meeting.dto.MinutesPatch;
import com.teamplemate.meeting.dto.MinutesResponse;
import com.teamplemate.meeting.dto.SpeakerResponse;
import com.teamplemate.meeting.dto.UtterancePage;
import com.teamplemate.meeting.service.MinutesConfirmService;
import com.teamplemate.meeting.service.MinutesService;
import com.teamplemate.meeting.service.SpeakerService;
import com.teamplemate.meeting.service.TranscriptService;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.CurrentMemberPort;
import jakarta.validation.Valid;
import java.util.regex.Pattern;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}/meetings/{meetingId}")
public class MinutesController {

    private static final Pattern ID = Pattern.compile("[1-9][0-9]{0,17}");

    private final CurrentMemberPort currentMember;
    private final MinutesService minutes;
    private final MinutesConfirmService confirmation;
    private final TranscriptService transcript;
    private final SpeakerService speakers;

    public MinutesController(CurrentMemberPort currentMember, MinutesService minutes, MinutesConfirmService confirmation, TranscriptService transcript,
            SpeakerService speakers) {
        this.currentMember = currentMember;
        this.minutes = minutes;
        this.confirmation = confirmation;
        this.transcript = transcript;
        this.speakers = speakers;
    }

    /** A049. */
    @GetMapping("/minutes")
    public MinutesResponse getMinutes(@PathVariable long roomId, @PathVariable long meetingId) {
        currentMember.require(roomId);
        return minutes.get(roomId, meetingId);
    }

    /** A050. OWNER 여부는 service가 확인한다. */
    @PutMapping("/minutes")
    public MinutesResponse updateMinutes(@PathVariable long roomId, @PathVariable long meetingId,
            @RequestBody @Valid MinutesPatch request) {
        return minutes.update(roomId, meetingId, currentMember.require(roomId), request);
    }

    /** A051. OWNER 여부와 멱등 처리는 service가 한다. Idempotency-Key 헤더가 없으면 스프링이 400으로 거절한다. */
    @PutMapping("/minutes/confirmation")
    public MinutesResponse confirmMinutes(@PathVariable long roomId, @PathVariable long meetingId,
            @RequestHeader("Idempotency-Key") String key, @RequestBody @Valid MinutesConfirm request) {
        return confirmation.confirm(roomId, meetingId, currentMember.require(roomId), key, request).body();
    }

    /** A052. */
    @GetMapping("/utterances")
    public UtterancePage utterances(@PathVariable long roomId, @PathVariable long meetingId,
            @RequestParam(required = false) String cursor, @RequestParam(required = false) Integer limit) {
        currentMember.require(roomId);
        return transcript.page(roomId, meetingId, cursor, limit);
    }

    /**
     * A053. 본문은 정확히 {"memberId": "id" 또는 null}이다. null과 "키 없음"을 구분해야 하므로
     * (키가 없으면 400) JsonNode로 받아 직접 확인한다.
     */
    @PutMapping("/speakers/{speakerId}")
    public SpeakerResponse mapSpeaker(@PathVariable long roomId, @PathVariable long meetingId,
            @PathVariable long speakerId, @RequestBody JsonNode request) {
        currentMember.require(roomId);
        return speakers.map(roomId, meetingId, speakerId, memberIdOf(request));
    }

    // 객체이고 키가 memberId 하나뿐이며, 값은 null 또는 ID 형식 문자열이어야 한다
    private static Long memberIdOf(JsonNode body) {
        if (body == null || !body.isObject() || body.size() != 1 || !body.has("memberId")) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        JsonNode value = body.get("memberId");
        if (value.isNull()) {
            return null;
        }
        if (!value.isString() || !ID.matcher(value.asString()).matches()) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        return Long.parseLong(value.asString());
    }
}
