package com.teamplemate.vote.repository;

import com.teamplemate.vote.entity.Ballot;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

/** 표 저장소. */
public interface BallotRepository extends JpaRepository<Ballot, Long> {

    List<Ballot> findByVoteIdIn(Collection<Long> voteIds);

    Optional<Ballot> findByVoteIdAndMemberId(long voteId, long memberId);
}
