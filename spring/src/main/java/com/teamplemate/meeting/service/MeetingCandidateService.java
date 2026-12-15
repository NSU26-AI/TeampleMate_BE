package com.teamplemate.meeting.service;

import com.teamplemate.meeting.dto.CandidateResponse;
import com.teamplemate.meeting.dto.CandidateSearch;
import com.teamplemate.meeting.dto.Operation95Request;
import com.teamplemate.meeting.entity.MeetingCandidate;
import com.teamplemate.meeting.entity.MeetingStatus;
import com.teamplemate.meeting.port.MeetingAvailabilityPort;
import com.teamplemate.meeting.repository.MeetingCandidateRepository;
import com.teamplemate.meeting.repository.MeetingParticipantRepository;
import com.teamplemate.meeting.repository.MeetingRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.idempotency.IdempotencyService;
import com.teamplemate.shared.idempotency.IdempotentResponse;
import com.teamplemate.shared.port.CurrentMemberPort.CurrentMember;
import com.teamplemate.shared.port.RoomClockPort;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

@Service
public class MeetingCandidateService {
    private static final String CALCULATION_VERSION = "V1_30MIN";
    private static final Duration LIFETIME = Duration.ofHours(24);

    private final MeetingRepository meetings;
    private final MeetingParticipantRepository participants;
    private final MeetingCandidateRepository candidates;
    private final MeetingAvailabilityPort availability;
    private final RoomClockPort clock;
    private final IdempotencyService idempotency;

    public MeetingCandidateService(MeetingRepository meetings, MeetingParticipantRepository participants,
            MeetingCandidateRepository candidates, MeetingAvailabilityPort availability, RoomClockPort clock,
            IdempotencyService idempotency) {
        this.meetings = meetings;
        this.participants = participants;
        this.candidates = candidates;
        this.availability = availability;
        this.clock = clock;
        this.idempotency = idempotency;
    }

    public IdempotentResponse<CandidateResponse.ListResult> search(long roomId, long meetingId, CurrentMember actor,
            String key, CandidateSearch input) {
        var requested = input.validated();
        String route = "/api/v1/rooms/" + roomId + "/meetings/" + meetingId + "/candidate-searches";
        return idempotency.execute(idempotency.scope("member:" + actor.memberId(), "POST", route), key, input,
                CandidateResponse.ListResult.class, () -> calculate(roomId, meetingId, requested));
    }

    public IdempotentResponse<CandidateResponse.ListResult> searchInternal(String key, Operation95Request input) {
        var requested = input.search().validated();
        return idempotency.execute(idempotency.scope("run:" + input.runId(), "POST",
                "/internal/v1/tools/find_meeting_slots"), key, input, CandidateResponse.ListResult.class,
                () -> calculate(Long.parseLong(input.roomId()), Long.parseLong(input.meetingId()), requested));
    }

    private IdempotentResponse<CandidateResponse.ListResult> calculate(long roomId, long meetingId,
            MeetingSlotCalculator.Search requested) {
        var meeting = meetings.lockForCoordination(roomId, meetingId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (meeting.getStatus() != MeetingStatus.DRAFT && meeting.getStatus() != MeetingStatus.VOTING) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        Set<Long> members = participants.findByMeetingIdOrderById(meetingId).stream()
                .map(p -> p.getMemberId()).collect(Collectors.toSet());
        if (members.isEmpty()) throw new ApiException(ErrorCode.INVALID_STATE, "회의 참석 예정자가 없습니다.");

        Instant now = clock.roomNow(roomId);
        Instant from = requested.from().isAfter(now) ? requested.from() : now.plusNanos(1);
        if (!from.isBefore(requested.to())) return result(List.of());
        var search = new MeetingSlotCalculator.Search(from, requested.to(), requested.durationMinutes(),
                requested.dayStart(), requested.dayEnd(), requested.includeWeekends());
        var busy = availability.busy(roomId, members, from, requested.to());
        var found = MeetingSlotCalculator.search(search, clock.roomZone(roomId), members, busy);
        var saved = found.stream().map(c -> {
            Instant expiry = now.plus(LIFETIME).isBefore(c.startsAt()) ? now.plus(LIFETIME) : c.startsAt();
            return MeetingCandidate.of(meetingId, c.startsAt(), c.endsAt(),
                    MeetingCandidate.Relaxation.valueOf(c.relaxation()), c.lateMemberId(), c.lateJoinAt(),
                    CALCULATION_VERSION, expiry);
        }).toList();
        var responses = candidates.saveAll(saved).stream().map(CandidateResponse::of).toList();
        return result(responses);
    }

    private static IdempotentResponse<CandidateResponse.ListResult> result(List<CandidateResponse> items) {
        return new IdempotentResponse<>(200, new CandidateResponse.ListResult(items));
    }
}
