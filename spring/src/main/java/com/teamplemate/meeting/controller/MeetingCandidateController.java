package com.teamplemate.meeting.controller;

import com.teamplemate.meeting.dto.CandidateResponse;
import com.teamplemate.meeting.dto.CandidateSearch;
import com.teamplemate.meeting.service.MeetingCandidateService;
import com.teamplemate.shared.port.CurrentMemberPort;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}/meetings/{meetingId}")
public class MeetingCandidateController {
    private final CurrentMemberPort currentMember;
    private final MeetingCandidateService candidates;

    public MeetingCandidateController(CurrentMemberPort currentMember, MeetingCandidateService candidates) {
        this.currentMember = currentMember;
        this.candidates = candidates;
    }

    @PostMapping("/candidate-searches")
    public ResponseEntity<java.util.List<CandidateResponse>> search(@PathVariable long roomId,
            @PathVariable long meetingId, @RequestHeader("Idempotency-Key") String key,
            @RequestBody @Valid CandidateSearch input) {
        var result = candidates.search(roomId, meetingId, currentMember.require(roomId), key, input);
        return ResponseEntity.status(result.status()).body(result.body().items());
    }
}
