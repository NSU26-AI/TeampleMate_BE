package com.teamplemate.job.repository;

import com.teamplemate.job.entity.AsyncJob;
import java.util.Optional;
import java.util.Collection;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.jpa.repository.JpaRepository;

public interface JobRepository extends JpaRepository<AsyncJob, Long> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select j from AsyncJob j where j.id = :id")
    Optional<AsyncJob> lockById(@Param("id") long id);
    Optional<AsyncJob> findByIdAndOwnerUserId(long id, long ownerUserId);
    boolean existsByOwnerUserIdAndKindAndResourceIdAndStatusIn(long ownerUserId, AsyncJob.Kind kind,
            long resourceId, Collection<AsyncJob.Status> statuses);
    boolean existsByRoomIdAndKindAndResourceIdAndStatusIn(long roomId, AsyncJob.Kind kind,
            long resourceId, Collection<AsyncJob.Status> statuses);
}
