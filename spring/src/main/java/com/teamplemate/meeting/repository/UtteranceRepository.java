package com.teamplemate.meeting.repository;

import com.teamplemate.meeting.entity.Utterance;
import org.springframework.data.jpa.repository.JpaRepository;

/** Utterance 저장소. meeting 도메인 안에서만 쓴다. */
public interface UtteranceRepository extends JpaRepository<Utterance, Long> {
}
