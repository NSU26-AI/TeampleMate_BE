package com.teamplemate.vote.repository;

import com.teamplemate.vote.entity.VoteEligibleMember;
import org.springframework.data.jpa.repository.JpaRepository;

/** 유권자 스냅샷 저장소. */
public interface VoteEligibleMemberRepository extends JpaRepository<VoteEligibleMember, Long> {

    boolean existsByVoteIdAndMemberId(long voteId, long memberId);
}
