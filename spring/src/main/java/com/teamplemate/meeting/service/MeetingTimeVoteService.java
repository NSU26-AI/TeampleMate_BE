/*
 * 회의 시간 투표 만들기(A041). 후보 1~3개를 다시 검증한 뒤 투표를 열고 회의를 VOTING으로 바꾼다.
 *
 * 누가 부르나: MeetingController.
 * 무엇을 부르나: MeetingCandidatePort(후보, A 소유), RoomClockPort(방 시각·timezone), VoteService(투표 열기),
 *               VoteQueryService(응답), IdempotencyService.
 *
 * 멱등 트랜잭션 안에서 회의 행을 잠그고 처리한다. 같은 회의에 투표가 둘 열리지 않는다(둘째는 VOTING이라 409).
 */
package com.teamplemate.meeting.service;

import com.teamplemate.meeting.dto.MeetingVoteInput;
import com.teamplemate.meeting.entity.Meeting;
import com.teamplemate.meeting.entity.MeetingStatus;
import com.teamplemate.meeting.port.MeetingCandidatePort;
import com.teamplemate.meeting.port.MeetingCandidatePort.Candidate;
import com.teamplemate.meeting.repository.MeetingRepository;
import com.teamplemate.shared.dto.VoteResponse;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.idempotency.IdempotencyService;
import com.teamplemate.shared.idempotency.IdempotentResponse;
import com.teamplemate.shared.port.CurrentMemberPort.CurrentMember;
import com.teamplemate.shared.port.OpenedVote;
import com.teamplemate.shared.port.RoomClockPort;
import com.teamplemate.vote.entity.VoteKind;
import com.teamplemate.vote.service.NewVote;
import com.teamplemate.vote.service.VoteQueryService;
import com.teamplemate.vote.service.VoteService;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Service;

@Service
public class MeetingTimeVoteService {

    // 투표 선택지의 action. MeetingTimeResultHandler가 이 값의 선택지를 채택 시각으로 읽는다
    static final String SELECT_SLOT = "SELECT_SLOT";

    private static final String TITLE = "회의 시간 투표";
    private static final DateTimeFormatter START_LABEL = DateTimeFormatter.ofPattern("M/d(E) HH:mm", Locale.KOREAN);
    private static final DateTimeFormatter END_LABEL = DateTimeFormatter.ofPattern("HH:mm", Locale.KOREAN);

    private final MeetingRepository meetings;
    private final MeetingCandidatePort candidates;
    private final RoomClockPort clock;
    private final VoteService votes;
    private final VoteQueryService queries;
    private final IdempotencyService idempotency;

    public MeetingTimeVoteService(MeetingRepository meetings, MeetingCandidatePort candidates, RoomClockPort clock,
            VoteService votes, VoteQueryService queries, IdempotencyService idempotency) {
        this.meetings = meetings;
        this.candidates = candidates;
        this.clock = clock;
        this.votes = votes;
        this.queries = queries;
        this.idempotency = idempotency;
    }

    /**
     * @return 방금 연 투표(201로 내보낸다)
     * @throws ApiException RESOURCE_NOT_FOUND(이 방의 회의·후보가 아님), INVALID_STATE(DRAFT가 아님),
     *                      VALIDATION_ERROR(후보 중복, 만료된 후보, 지난 마감 시각), IDEMPOTENCY_KEY_REUSED,
     *                      DEPENDENCY_UNAVAILABLE(후보 연동 전)
     */
    public VoteResponse create(long roomId, long meetingId, CurrentMember actor, String key, MeetingVoteInput input) {
        if (meetings.findByIdAndRoomId(meetingId, roomId).isEmpty()) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        List<Long> ids = input.candidateIds().stream().map(Long::parseLong).toList();
        if (new HashSet<>(ids).size() != ids.size()) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "같은 후보를 두 번 고를 수 없습니다.");
        }
        return idempotency.execute(
                idempotency.scope("member:" + actor.memberId(), "POST",
                        "/api/v1/rooms/" + roomId + "/meetings/" + meetingId + "/time-votes"),
                key, input, VoteResponse.class,
                () -> new IdempotentResponse<>(201, open(roomId, meetingId, actor.memberId(), ids, input)))
                .body();
    }

    // 멱등 트랜잭션 안에서 부른다
    private VoteResponse open(long roomId, long meetingId, long memberId, List<Long> ids, MeetingVoteInput input) {
        Meeting meeting = meetings.findForUpdate(meetingId, roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        // DRAFT는 처음 여는 것이고, VOTING은 앞 투표가 끝났을 때만 다시 연다. 확정된 회의나 열린 투표가 있으면 거절한다
        boolean reopen = meeting.getStatus() == MeetingStatus.VOTING;
        if (meeting.getStatus() != MeetingStatus.DRAFT && !reopen) {
            throw new ApiException(ErrorCode.INVALID_STATE, "이미 일정이 정해졌거나 투표할 수 없는 회의입니다.");
        }
        if (reopen && queries.hasOpenVoteForMeeting(meetingId)) {
            throw new ApiException(ErrorCode.INVALID_STATE, "이미 열린 투표가 있습니다.");
        }
        Instant now = clock.roomNow(roomId);
        if (!input.closesAt().isAfter(now)) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "투표 마감 시각은 지금보다 뒤여야 합니다.");
        }
        // 후보는 투표를 열 때 다시 검증한다(ERD: 일정이 바뀌어 무효가 된 후보로는 열 수 없다)
        Map<Long, Candidate> found = new LinkedHashMap<>();
        candidates.find(roomId, meetingId, ids).forEach(candidate -> found.put(candidate.id(), candidate));
        if (!found.keySet().containsAll(ids)) {
            // 다른 방·다른 회의의 후보는 존재 자체를 숨긴다
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        // 투표가 후보 만료 뒤까지 열려 있으면 만료된 후보가 채택될 수 있으므로, 가장 빠른 만료 시각을 넘지 못한다
        Instant earliestExpiry = found.values().stream().map(Candidate::expiresAt).min(Instant::compareTo).orElseThrow();
        if (input.closesAt().isAfter(earliestExpiry)) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "투표 마감 시각이 후보 만료 시각보다 늦을 수 없습니다.");
        }
        ZoneId zone = clock.roomZone(roomId);
        List<NewVote.NewOption> options = ids.stream().map(found::get).map(candidate -> {
            if (!candidate.expiresAt().isAfter(now)) {
                throw new ApiException(ErrorCode.VALIDATION_ERROR, "만료된 후보는 투표에 쓸 수 없습니다.");
            }
            return option(candidate, zone);
        }).toList();

        OpenedVote opened = votes.open(new NewVote(roomId, VoteKind.MEETING_TIME, meetingId, null, null, TITLE,
                input.closesAt(), options));
        if (reopen) {
            meeting.restartVoting(now);
        } else {
            meeting.startVoting();
        }
        return queries.get(roomId, opened.voteId(), memberId);
    }

    private static NewVote.NewOption option(Candidate candidate, ZoneId zone) {
        String label = START_LABEL.format(candidate.startsAt().atZone(zone)) + "–"
                + END_LABEL.format(candidate.endsAt().atZone(zone));
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("candidateId", candidate.id());
        parameters.put("startsAt", candidate.startsAt().toString());
        parameters.put("endsAt", candidate.endsAt().toString());
        return new NewVote.NewOption(label, SELECT_SLOT, parameters);
    }
}
