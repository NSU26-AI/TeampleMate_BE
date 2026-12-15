package com.teamplemate.room.repository;

import com.teamplemate.room.entity.RoomInvite;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

public interface RoomInviteRepository extends JpaRepository<RoomInvite, Long> {
    Optional<RoomInvite> findByTokenHash(String tokenHash);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<RoomInvite> findLockedByTokenHash(String tokenHash);
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<RoomInvite> findByRoomIdAndId(long roomId, long id);
}
