package com.teamplemate.vote.repository;

import com.teamplemate.vote.entity.VoteEligibleMember;
import org.springframework.data.jpa.repository.JpaRepository;

/** 유권자 스냅샷 저장소. */
public interface VoteEligibleMemberRepository extends JpaRepository<VoteEligibleMember, Long> {

    /** 한 투표의 유권자 수(전원 투표 판정용). 투표를 열 때 고정된 스냅샷 기준이다. */
    long countByVoteId(long voteId);

    boolean existsByVoteIdAndMemberId(long voteId, long memberId);
}
