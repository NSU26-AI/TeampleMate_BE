package com.teamplemate.meeting.controller;

import com.teamplemate.meeting.dto.CandidateResponse;
import com.teamplemate.meeting.dto.Operation95Request;
import com.teamplemate.meeting.service.MeetingCandidateService;
import com.teamplemate.shared.agent.AgentTool;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/v1/tools")
public class MeetingSlotsToolController {
    private final MeetingCandidateService candidates;

    public MeetingSlotsToolController(MeetingCandidateService candidates) {
        this.candidates = candidates;
    }

    // 회의 상태는 변경하지 않는다. 계산한 후보 스냅샷은 후속 투표에 재사용한다.
    @AgentTool(name = "find_meeting_slots", write = false, defaultReason = "회의 후보 시간을 조회했습니다.")
    @PostMapping("/find_meeting_slots")
    public List<CandidateResponse> find(@RequestHeader("Idempotency-Key") @NotBlank String key,
            @RequestBody @Valid Operation95Request request) {
        return candidates.searchInternal(key, request).body().items();
    }
}
