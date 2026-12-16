package com.teamplemate.vote.repository;

import com.teamplemate.vote.entity.Ballot;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

/** 표 저장소. */
public interface BallotRepository extends JpaRepository<Ballot, Long> {

    List<Ballot> findByVoteIdIn(Collection<Long> voteIds);

    /** 한 투표에 지금까지 모인 표 수(전원 투표 판정용). */
    long countByVoteId(long voteId);

    Optional<Ballot> findByVoteIdAndMemberId(long voteId, long memberId);
}
