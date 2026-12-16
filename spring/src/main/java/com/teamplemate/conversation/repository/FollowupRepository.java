/* 팔로업 저장소. conversation 도메인의 서비스만 쓴다. */
package com.teamplemate.conversation.repository;

import com.teamplemate.conversation.entity.Followup;
import jakarta.persistence.LockModeType;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface FollowupRepository extends JpaRepository<Followup, Long> {

    /** 이 방의 업무마다 최근 분류된 답장 한 건. 동률이면 ID가 큰 기록을 선택한다. */
    @Query(value = """
            select distinct on (task_id) *
            from followups
            where room_id = :roomId and reply_class is not null
            order by task_id, responded_at desc nulls last, id desc
            """, nativeQuery = true)
    List<Followup> findLatestClassifiedByRoomId(@Param("roomId") long roomId);

    /** 이 답장 메시지가 첫 답장으로 기록된 팔로업 행(잠금 없이 읽기). REPLY 문맥 제공자가 쓴다. */
    Optional<Followup> findByRoomIdAndReplyMessageId(long roomId, long replyMessageId);

    /** 이 방에서 이 사람에게 질문한 기록 전부. 하루 1건이라 많지 않다. */
    List<Followup> findByRoomIdAndMemberId(long roomId, long memberId);

    /** 이 방에서 방 현지 날짜 localDate에 질문한 기록. 하루 1회 제한 때문에 사람당 최대 1건이다. */
    List<Followup> findByRoomIdAndLocalDate(long roomId, LocalDate localDate);

    /** 이 방에서 from(포함)부터 before(제외)까지의 날짜에 물었고 아직 답장이 없는 질문의 수. */
    int countByRoomIdAndReplyMessageIdIsNullAndLocalDateGreaterThanEqualAndLocalDateLessThan(long roomId,
            LocalDate from, LocalDate before);

    /**
     * 이 질문 메시지의 팔로업 행을 잠그고 읽는다(SELECT ... FOR UPDATE). 동시에 온 답장 중 하나만
     * "첫 답장"이 되게 한다. 트랜잭션의 첫 조회여야 앞 요청이 커밋한 값을 본다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<Followup> findForUpdateByRoomIdAndQuestionMessageId(long roomId, long questionMessageId);

    /** 이 답장 메시지가 첫 답장으로 기록된 팔로업 행을 잠그고 읽는다. 분류를 두 번 적용하지 않기 위해서다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<Followup> findForUpdateByRoomIdAndReplyMessageId(long roomId, long replyMessageId);
}
