/* 팔로업 저장소. conversation 도메인의 서비스만 쓴다. */
package com.teamplemate.conversation.repository;

import com.teamplemate.conversation.entity.Followup;
import org.springframework.data.jpa.repository.JpaRepository;

public interface FollowupRepository extends JpaRepository<Followup, Long> {
}
