/* 팔로업 저장소. conversation 도메인의 서비스만 쓴다. */
package com.teamplemate.conversation.repository;

import com.teamplemate.conversation.entity.Followup;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface FollowupRepository extends JpaRepository<Followup, Long> {

    /** 이 방에서 이 사람에게 질문한 기록 전부. 하루 1건이라 많지 않다. */
    List<Followup> findByRoomIdAndMemberId(long roomId, long memberId);
}
