package com.teamplemate.room.repository;

import com.teamplemate.room.entity.Room;
import com.teamplemate.room.entity.RoomMember;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RoomRepository extends JpaRepository<Room, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT r FROM Room r WHERE r.id = :id")
    Optional<Room> lockById(@Param("id") long id);
    @Query("""
            SELECT r FROM Room r WHERE EXISTS (
                SELECT m.id FROM RoomMember m WHERE m.roomId = r.id AND m.userId = :userId AND m.status = :status
            ) ORDER BY r.createdAt DESC, r.id DESC
            """)
    List<Room> findForMember(@Param("userId") long userId, @Param("status") RoomMember.Status status, Pageable page);

    @Query("""
            SELECT r FROM Room r WHERE EXISTS (
                SELECT m.id FROM RoomMember m WHERE m.roomId = r.id AND m.userId = :userId AND m.status = :status
            ) AND (r.createdAt < :createdAt OR (r.createdAt = :createdAt AND r.id < :roomId))
            ORDER BY r.createdAt DESC, r.id DESC
            """)
    List<Room> findForMemberBefore(@Param("userId") long userId, @Param("status") RoomMember.Status status,
            @Param("createdAt") Instant createdAt, @Param("roomId") long roomId, Pageable page);

    /** 생성 트랜잭션에서만 호출한다. 초기 소유자 연결은 최초 version(1)을 증가시키지 않는다. */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            UPDATE rooms SET owner_member_id = :memberId
            WHERE id = :roomId AND owner_member_id IS NULL
            """, nativeQuery = true)
    int initializeOwner(@Param("roomId") long roomId, @Param("memberId") long memberId);
}
