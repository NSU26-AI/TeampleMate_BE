package com.teamplemate.room.repository;

import com.teamplemate.room.entity.Room;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RoomRepository extends JpaRepository<Room, Long> {
    /** 생성 트랜잭션에서만 호출한다. 초기 소유자 연결은 최초 version(1)을 증가시키지 않는다. */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            UPDATE rooms SET owner_member_id = :memberId
            WHERE id = :roomId AND owner_member_id IS NULL
            """, nativeQuery = true)
    int initializeOwner(@Param("roomId") long roomId, @Param("memberId") long memberId);
}
