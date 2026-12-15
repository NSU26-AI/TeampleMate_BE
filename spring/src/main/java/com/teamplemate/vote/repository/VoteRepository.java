package com.teamplemate.vote.repository;

import com.teamplemate.vote.entity.Vote;
import org.springframework.data.jpa.repository.JpaRepository;

/** 투표 본체 저장소. vote 도메인 안에서만 쓴다. */
public interface VoteRepository extends JpaRepository<Vote, Long> {
}
