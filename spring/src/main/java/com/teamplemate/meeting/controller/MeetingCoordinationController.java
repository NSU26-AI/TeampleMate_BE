package com.teamplemate.meeting.controller;

import com.teamplemate.meeting.dto.MeetingInput;
import com.teamplemate.meeting.dto.MeetingPage;
import com.teamplemate.meeting.dto.MeetingResponse;
import com.teamplemate.meeting.service.MeetingCoordinationService;
import com.teamplemate.meeting.service.MeetingQueryService;
import com.teamplemate.shared.port.CurrentMemberPort;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}/meetings")
public class MeetingCoordinationController {
    private final CurrentMemberPort currentMember;
    private final MeetingCoordinationService coordination;
    private final MeetingQueryService queries;

    public MeetingCoordinationController(CurrentMemberPort currentMember, MeetingCoordinationService coordination,
            MeetingQueryService queries) {
        this.currentMember = currentMember;
        this.coordination = coordination;
        this.queries = queries;
    }

    @GetMapping
    public MeetingPage list(@PathVariable long roomId, @RequestParam(required = false) String cursor,
            @RequestParam(required = false) String limit) {
        currentMember.require(roomId);
        return queries.list(roomId, cursor, limit);
    }

    @GetMapping("/{meetingId}")
    public MeetingResponse get(@PathVariable long roomId, @PathVariable long meetingId) {
        currentMember.require(roomId);
        return queries.get(roomId, meetingId);
    }

    @PostMapping
    public ResponseEntity<MeetingResponse> create(@PathVariable long roomId,
            @RequestHeader("Idempotency-Key") String key, @RequestBody @Valid MeetingInput input) {
        var result = coordination.create(roomId, currentMember.require(roomId), key, input);
        return ResponseEntity.status(result.status()).body(result.body());
    }
}
