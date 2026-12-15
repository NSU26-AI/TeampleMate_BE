package com.teamplemate.room.repository;

import com.teamplemate.room.entity.RoomMember;
import java.util.Optional;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import jakarta.persistence.LockModeType;

public interface RoomMemberRepository extends JpaRepository<RoomMember, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<RoomMember> findByRoomIdAndUserId(long roomId, long userId);
    boolean existsByRoomIdAndNicknameAndUserIdNot(long roomId, String nickname, long userId);
    Optional<RoomMember> findByRoomIdAndUserIdAndStatus(long roomId, long userId, RoomMember.Status status);
    List<RoomMember> findByRoomIdAndStatusOrderByCreatedAtDescIdDesc(long roomId, RoomMember.Status status);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<RoomMember> findByRoomIdAndIdAndStatus(long roomId, long id, RoomMember.Status status);
}
