package com.teamplemate.room.repository;

import com.teamplemate.room.entity.RoomMember;
import java.util.Optional;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RoomMemberRepository extends JpaRepository<RoomMember, Long> {
    Optional<RoomMember> findByRoomIdAndUserIdAndStatus(long roomId, long userId, RoomMember.Status status);
    List<RoomMember> findByRoomIdAndStatusOrderByCreatedAtDescIdDesc(long roomId, RoomMember.Status status);
}
