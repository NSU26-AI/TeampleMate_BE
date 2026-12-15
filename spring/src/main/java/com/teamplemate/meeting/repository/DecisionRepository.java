package com.teamplemate.meeting.repository;

import com.teamplemate.meeting.entity.Decision;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

/** Decision 저장소. meeting 도메인 안에서만 쓴다. */
public interface DecisionRepository extends JpaRepository<Decision, Long> {

    /** 이 회의의 결정을 만든 순서(id 오름차순)로 돌려준다. */
    List<Decision> findByMeetingIdOrderById(long meetingId);
}
