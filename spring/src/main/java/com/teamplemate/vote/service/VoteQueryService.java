/*
 * 투표 조회(A066, A067). 득표 수와 요청자 자신의 선택만 돌려준다. 누가 무엇을 골랐는지는 내보내지 않는다.
 *
 * 누가 부르나: VoteController, BallotService·VoteResolutionService(응답 만들기).
 * 무엇을 부르나: vote 저장소, RoomClockPort.
 */
package com.teamplemate.vote.service;

import com.teamplemate.shared.dto.VoteResponse;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.RoomClockPort;
import com.teamplemate.vote.dto.VotePage;
import com.teamplemate.vote.entity.Ballot;
import com.teamplemate.vote.entity.Vote;
import com.teamplemate.vote.entity.VoteOption;
import com.teamplemate.vote.entity.VoteStatus;
import com.teamplemate.vote.repository.BallotRepository;
import com.teamplemate.vote.repository.VoteOptionRepository;
import com.teamplemate.vote.repository.VoteRepository;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class VoteQueryService {

    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 100;

    private final VoteRepository votes;
    private final VoteOptionRepository options;
    private final BallotRepository ballots;
    private final RoomClockPort clock;

    public VoteQueryService(VoteRepository votes, VoteOptionRepository options, BallotRepository ballots,
            RoomClockPort clock) {
        this.votes = votes;
        this.options = options;
        this.ballots = ballots;
        this.clock = clock;
    }

    /** @throws ApiException 이 방의 투표가 아니면 RESOURCE_NOT_FOUND(다른 방의 존재를 숨긴다) */
    @Transactional(readOnly = true)
    public VoteResponse get(long roomId, long voteId, long memberId) {
        Vote vote = votes.findByIdAndRoomId(voteId, roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        return respond(List.of(vote), memberId, clock.roomNow(roomId)).getFirst();
    }

    /**
     * 이 회의에 아직 끝나지 않은 투표가 있는가. OPEN(표 받는 중)과 CLOSED(마감했지만 결과 적용 전, 동률 결정 대기 포함)가
     * 열린 투표다. CANCELLED·APPLIED는 끝난 투표다. 회의 시간 투표를 다시 열 수 있는지 판단할 때 쓴다.
     */
    @Transactional(readOnly = true)
    public boolean hasOpenVoteForMeeting(long meetingId) {
        return votes.existsByMeetingIdAndStatusIn(meetingId, List.of(VoteStatus.OPEN, VoteStatus.CLOSED));
    }

    /**
     * 이 방에서 표를 받는 중인 투표들의 마감 시각(데모 "다음 상황으로"의 후보, 이슈 #149). 투표 내용은 내보내지 않는다.
     */
    @Transactional(readOnly = true)
    public List<Instant> openCloseTimes(long roomId) {
        return votes.findOpenClosesAt(roomId);
    }

    /**
     * @param cursor 앞 페이지 마지막 투표의 ID. 없으면 처음부터
     * @param limit  1~100. 없으면 20
     */
    @Transactional(readOnly = true)
    public VotePage page(long roomId, long memberId, String cursor, Integer limit) {
        int size = limit == null ? DEFAULT_LIMIT : limit;
        if (size < 1 || size > MAX_LIMIT || (cursor != null && !cursor.matches("[1-9][0-9]{0,17}"))) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        long before = cursor == null ? Long.MAX_VALUE : Long.parseLong(cursor);
        // 하나 더 읽어 다음 페이지가 있는지 확인한다
        List<Vote> found = votes.findByRoomIdAndIdLessThanOrderByIdDesc(roomId, before, Limit.of(size + 1));
        List<Vote> shown = found.size() > size ? found.subList(0, size) : found;
        String next = found.size() > size ? String.valueOf(shown.getLast().getId()) : null;
        return new VotePage(respond(shown, memberId, clock.roomNow(roomId)), next);
    }

    private List<VoteResponse> respond(List<Vote> found, long memberId, Instant now) {
        List<Long> ids = found.stream().map(Vote::getId).toList();
        Map<Long, List<VoteOption>> optionsByVote = options.findByVoteIdInOrderByPositionAscIdAsc(ids).stream()
                .collect(Collectors.groupingBy(VoteOption::getVoteId));
        List<Ballot> cast = ballots.findByVoteIdIn(ids);
        Map<Long, Long> counts = cast.stream()
                .collect(Collectors.groupingBy(Ballot::getOptionId, Collectors.counting()));
        // 선택지 ID는 투표마다 다르므로 요청자가 고른 선택지 집합만 있으면 된다
        Map<Long, Long> mine = cast.stream().filter(ballot -> ballot.getMemberId() == memberId)
                .collect(Collectors.toMap(Ballot::getOptionId, Ballot::getMemberId));

        return found.stream().map(vote -> {
            List<VoteOption> own = optionsByVote.getOrDefault(vote.getId(), List.of());
            String myOptionId = own.stream().filter(option -> mine.containsKey(option.getId()))
                    .map(option -> String.valueOf(option.getId())).findFirst().orElse(null);
            // 마감 시각이 지났으면 아직 닫는 작업이 돌기 전이라도 닫힌 것으로 보여 준다(A068)
            VoteStatus status = vote.getStatus() == VoteStatus.OPEN && !vote.isAcceptingAt(now)
                    ? VoteStatus.CLOSED
                    : vote.getStatus();
            return new VoteResponse(String.valueOf(vote.getId()), String.valueOf(vote.getRoomId()),
                    vote.getKind().name(), vote.getTitle(), status.name(), vote.getClosesAt(),
                    own.stream().map(option -> new VoteResponse.Option(String.valueOf(option.getId()),
                            option.getLabel(), option.getAction(),
                            counts.getOrDefault(option.getId(), 0L).intValue())).toList(),
                    myOptionId,
                    vote.getWinningOptionId() == null ? null : String.valueOf(vote.getWinningOptionId()),
                    vote.getStatus() == VoteStatus.CLOSED && vote.getWinningOptionId() == null);
        }).toList();
    }
}
