/*
 * 투표 외부 API(A066 목록, A067 상세, A068 내 투표, A069 동률·무투표 해결). 권한은 MEMBER이고 A068은 유권자만, A069는 방장만이다.
 *
 * 누가 부르나: 모바일 PWA.
 * 무엇을 부르나: CurrentMemberPort로 방 구성원인지 확인한 뒤 vote 서비스를 부른다.
 * 오류 응답은 BApiExceptionHandler가 만든다.
 */
package com.teamplemate.vote.controller;

import com.teamplemate.shared.dto.VoteResponse;
import com.teamplemate.shared.port.CurrentMemberPort;
import com.teamplemate.vote.dto.BallotRequest;
import com.teamplemate.vote.dto.VotePage;
import com.teamplemate.vote.service.BallotService;
import com.teamplemate.vote.service.VoteQueryService;
import com.teamplemate.vote.service.VoteResolutionService;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/rooms/{roomId}/votes")
public class VoteController {

    private final CurrentMemberPort currentMember;
    private final VoteQueryService queries;
    private final BallotService ballots;
    private final VoteResolutionService resolutions;

    public VoteController(CurrentMemberPort currentMember, VoteQueryService queries, BallotService ballots,
            VoteResolutionService resolutions) {
        this.currentMember = currentMember;
        this.queries = queries;
        this.ballots = ballots;
        this.resolutions = resolutions;
    }

    /** A066. */
    @GetMapping
    public VotePage list(@PathVariable long roomId,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        long memberId = currentMember.require(roomId).memberId();
        return queries.page(roomId, memberId, cursor, limit);
    }

    /** A067. */
    @GetMapping("/{voteId}")
    public VoteResponse get(@PathVariable long roomId, @PathVariable long voteId) {
        return queries.get(roomId, voteId, currentMember.require(roomId).memberId());
    }

    /** A068. */
    @PutMapping("/{voteId}/ballots/me")
    public VoteResponse cast(@PathVariable long roomId, @PathVariable long voteId,
            @RequestBody @Valid BallotRequest request) {
        long memberId = currentMember.require(roomId).memberId();
        return ballots.cast(roomId, voteId, memberId, Long.parseLong(request.optionId()));
    }

    /** A069. */
    @PostMapping("/{voteId}/resolution")
    public VoteResponse resolve(@PathVariable long roomId, @PathVariable long voteId,
            @RequestHeader("Idempotency-Key") String key, @RequestBody @Valid BallotRequest request) {
        return resolutions.resolve(roomId, voteId, currentMember.require(roomId),
                Long.parseLong(request.optionId()), key);
    }
}
