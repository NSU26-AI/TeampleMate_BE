/* 팔로업 저장소. conversation 도메인의 서비스만 쓴다. */
package com.teamplemate.conversation.repository;

import com.teamplemate.conversation.entity.Followup;
import jakarta.persistence.LockModeType;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

public interface FollowupRepository extends JpaRepository<Followup, Long> {

    /** 이 답장 메시지가 첫 답장으로 기록된 팔로업 행(잠금 없이 읽기). REPLY 문맥 제공자가 쓴다. */
    Optional<Followup> findByRoomIdAndReplyMessageId(long roomId, long replyMessageId);

    /** 이 방에서 이 사람에게 질문한 기록 전부. 하루 1건이라 많지 않다. */
    List<Followup> findByRoomIdAndMemberId(long roomId, long memberId);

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

    /**
     * 이 방에서 답장이 있는 팔로업을 최근 응답 순으로 읽는다(같은 시각이면 나중에 만든 것이 먼저).
     * 업무마다 "가장 최근 응답"을 고르는 데 쓴다. 팔로업은 사람당 하루 1건이라 양이 많지 않다.
     */
    List<Followup> findByRoomIdAndReplyMessageIdIsNotNullAndRespondedAtIsNotNullOrderByRespondedAtDescIdDesc(
            long roomId);
}
