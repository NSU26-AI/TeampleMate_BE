package com.teamplemate.meeting.repository;

import com.teamplemate.meeting.entity.MeetingParticipant;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** MeetingParticipant 저장소. meeting 도메인 안에서만 쓴다. */
public interface MeetingParticipantRepository extends JpaRepository<MeetingParticipant, Long> {

    /** 회의의 참석 예정자 전원. 응답 순서가 흔들리지 않게 id 순으로 돌려준다. */
    List<MeetingParticipant> findByMeetingIdOrderById(long meetingId);

    /** 여러 회의의 참석 예정자를 한 번에 읽는다(출석 통계에서 회의마다 조회하는 N+1을 피한다). */
    List<MeetingParticipant> findByMeetingIdIn(java.util.Collection<Long> meetingIds);

    /** 한 회의의 한 팀원. 참석 예정자가 아니면 비어 있다. */
    Optional<MeetingParticipant> findByMeetingIdAndMemberId(long meetingId, long memberId);

    /**
     * 도착 시각을 아직 없을 때만 넣는다(원자 UPDATE). 동시에 두 요청이 와도 먼저 저장된 값이 덮어써지지 않는다.
     * 영속성 컨텍스트를 비워, 이어서 다시 읽을 때 DB의 최신 값을 얻게 한다.
     *
     * @return 바뀐 행 수(이미 있으면 0)
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update MeetingParticipant p set p.arrivedAt = :at "
            + "where p.meetingId = :meetingId and p.memberId = :memberId and p.arrivedAt is null")
    int markArrivedIfAbsent(@Param("meetingId") long meetingId, @Param("memberId") long memberId,
            @Param("at") Instant at);

    /** 녹음 동의 시각을 아직 없을 때만 넣는다. markArrivedIfAbsent와 같은 방식이다. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update MeetingParticipant p set p.recordingConsentAt = :at "
            + "where p.meetingId = :meetingId and p.memberId = :memberId and p.recordingConsentAt is null")
    int markConsentIfAbsent(@Param("meetingId") long meetingId, @Param("memberId") long memberId,
            @Param("at") Instant at);
}
