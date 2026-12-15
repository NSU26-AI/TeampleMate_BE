package com.teamplemate.meeting.dto;

import com.teamplemate.meeting.entity.MeetingCandidate;
import java.time.Instant;
import java.util.List;

public record CandidateResponse(String id, Instant startsAt, Instant endsAt, String relaxation, String lateMemberId,
        Instant lateJoinAt, Instant expiresAt) {
    public static CandidateResponse of(MeetingCandidate candidate) {
        return new CandidateResponse(candidate.getId().toString(), candidate.getStartsAt(), candidate.getEndsAt(),
                candidate.getRelaxation().name(), candidate.getLateMemberId() == null ? null
                        : candidate.getLateMemberId().toString(), candidate.getLateJoinAt(), candidate.getExpiresAt());
    }

    public record ListResult(List<CandidateResponse> items) { }
}
