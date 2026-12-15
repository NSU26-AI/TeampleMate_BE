package com.teamplemate.meeting.repository;

import com.teamplemate.meeting.entity.Utterance;
import java.util.Collection;
import java.util.List;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

/** Utterance 저장소. meeting 도메인 안에서만 쓴다. */
public interface UtteranceRepository extends JpaRepository<Utterance, Long> {

    /** sequence가 after보다 큰 발언을 순번 오름차순으로 limit건 읽는다(A052 cursor 페이지). */
    List<Utterance> findByMeetingIdAndSequenceGreaterThanOrderBySequence(long meetingId, int after, Limit limit);

    /** 주어진 id 중 이 회의에 속한 발언의 id만 돌려준다(결정의 근거 발언 검증용). */
    @Query("select u.id from Utterance u where u.meetingId = :meetingId and u.id in :ids")
    List<Long> findIdsByMeetingIdAndIdIn(long meetingId, Collection<Long> ids);
}
