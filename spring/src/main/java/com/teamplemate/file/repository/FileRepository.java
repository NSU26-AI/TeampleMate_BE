package com.teamplemate.file.repository;

import com.teamplemate.file.entity.StoredFile;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;

public interface FileRepository extends JpaRepository<StoredFile, Long> {
    Optional<StoredFile> findByIdAndOwnerUserId(long id, long ownerUserId);
}
