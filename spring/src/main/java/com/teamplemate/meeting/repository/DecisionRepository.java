package com.teamplemate.meeting.repository;

import com.teamplemate.meeting.entity.Decision;
import org.springframework.data.jpa.repository.JpaRepository;

/** Decision 저장소. meeting 도메인 안에서만 쓴다. */
public interface DecisionRepository extends JpaRepository<Decision, Long> {
}
