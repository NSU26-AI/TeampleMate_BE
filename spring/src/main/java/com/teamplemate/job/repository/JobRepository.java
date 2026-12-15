package com.teamplemate.job.repository;

import com.teamplemate.job.entity.AsyncJob;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface JobRepository extends JpaRepository<AsyncJob, Long> {
    Optional<AsyncJob> findByIdAndOwnerUserId(long id, long ownerUserId);
}
