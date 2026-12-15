package com.teamplemate.vote.repository;

import com.teamplemate.vote.entity.VoteOption;
import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

/** 선택지 저장소. */
public interface VoteOptionRepository extends JpaRepository<VoteOption, Long> {

    List<VoteOption> findByVoteIdInOrderByPositionAscIdAsc(Collection<Long> voteIds);
}
