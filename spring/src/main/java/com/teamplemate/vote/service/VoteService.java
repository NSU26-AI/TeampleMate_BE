/*
 * 투표를 연다. 유권자는 이 시점의 활성 팀원으로 고정한다(ERD 4절 투표).
 *
 * 누가 부르나: vote/port의 ReassignVoteAdapter, RuleVoteAdapter.
 * 무엇을 부르나: vote 저장소, VoterPort.
 *
 * 호출자의 트랜잭션에 참여한다. 게시나 재배분이 롤백되면 투표도 남지 않아야 한다.
 */
package com.teamplemate.vote.service;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.OpenedVote;
import com.teamplemate.vote.entity.Vote;
import com.teamplemate.vote.entity.VoteEligibleMember;
import com.teamplemate.vote.entity.VoteOption;
import com.teamplemate.vote.port.VoterPort;
import com.teamplemate.vote.repository.VoteEligibleMemberRepository;
import com.teamplemate.vote.repository.VoteOptionRepository;
import com.teamplemate.vote.repository.VoteRepository;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class VoteService {

    private final VoteRepository votes;
    private final VoteOptionRepository options;
    private final VoteEligibleMemberRepository eligible;
    private final VoterPort voters;

    public VoteService(VoteRepository votes, VoteOptionRepository options, VoteEligibleMemberRepository eligible,
            VoterPort voters) {
        this.votes = votes;
        this.options = options;
        this.eligible = eligible;
        this.voters = voters;
    }

    /**
     * @return 방금 연 투표
     * @throws ApiException 투표할 활성 팀원이 없으면 INVALID_STATE
     */
    @Transactional
    public OpenedVote open(NewVote request) {
        List<Long> memberIds = voters.activeMemberIds(request.roomId());
        if (memberIds.isEmpty()) {
            throw new ApiException(ErrorCode.INVALID_STATE, "투표할 팀원이 없습니다.");
        }
        Vote vote = votes.save(Vote.open(request.roomId(), request.kind(), request.meetingId(),
                request.taskId(), request.ruleProposalId(), request.title(), request.closesAt()));
        List<OpenedVote.OpenedOption> opened = new ArrayList<>();
        for (int position = 0; position < request.options().size(); position++) {
            NewVote.NewOption option = request.options().get(position);
            VoteOption saved = options.save(VoteOption.of(vote.getId(), option.label(), option.action(),
                    option.parameters(), position));
            opened.add(new OpenedVote.OpenedOption(saved.getId(), saved.getLabel(), saved.getAction()));
        }
        eligible.saveAll(memberIds.stream().map(id -> VoteEligibleMember.of(vote.getId(), id)).toList());
        return new OpenedVote(vote.getId(), vote.getStatus().name(), vote.getClosesAt(), opened);
    }
}
