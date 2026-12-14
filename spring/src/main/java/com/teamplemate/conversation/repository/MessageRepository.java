/* 메시지 저장소. conversation 도메인의 서비스만 쓴다. */
package com.teamplemate.conversation.repository;

import com.teamplemate.conversation.entity.Message;
import com.teamplemate.conversation.entity.Visibility;
import java.util.List;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface MessageRepository extends JpaRepository<Message, Long> {

    /**
     * 이 방의 순번 매기기를 한 줄로 세운다. PostgreSQL의 advisory lock(행이 아니라 숫자에 거는 잠금)이며
     * 트랜잭션이 끝나면 저절로 풀린다. 같은 트랜잭션에서 여러 번 불러도 된다. 반드시 트랜잭션 안에서 부른다.
     */
    @Query(value = "select 1 from pg_advisory_xact_lock(:roomId)", nativeQuery = true)
    int lockRoom(long roomId);

    /** 이 방 팀 메시지의 가장 큰 순번. 1:1 메시지는 세지 않는다(세면 팀 순번에 빈 번호가 생긴다). 없으면 0. */
    @Query("select coalesce(max(m.sequence), 0) from Message m where m.roomId = :roomId and m.visibility = 'TEAM'")
    long maxTeamSequence(long roomId);

    /** 한 사람의 1:1 메시지 중 가장 큰 순번. 순번은 (방, 주인)마다 따로 센다. 없으면 0. */
    @Query("select coalesce(max(m.sequence), 0) from Message m "
            + "where m.roomId = :roomId and m.visibility = 'PRIVATE' and m.privateMemberId = :ownerMemberId")
    long maxPrivateSequence(long roomId, long ownerMemberId);

    /** before보다 작은 순번의 메시지를 최신순으로 읽는다. */
    List<Message> findByRoomIdAndVisibilityAndSequenceLessThanOrderBySequenceDesc(long roomId,
            Visibility visibility, long before, Limit limit);

    /** 한 사람의 1:1 메시지를 before보다 작은 순번부터 최신순으로 읽는다. 소유자 조건이 남의 대화를 막는다. */
    List<Message> findByRoomIdAndVisibilityAndPrivateMemberIdAndSequenceLessThanOrderBySequenceDesc(long roomId,
            Visibility visibility, long privateMemberId, long before, Limit limit);
}
