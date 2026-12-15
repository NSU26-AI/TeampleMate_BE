package com.teamplemate.file.repository;

import com.teamplemate.file.entity.StoredFile;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;

public interface FileRepository extends JpaRepository<StoredFile, Long> {
    /** 방과 종류까지 함께 맞는 파일만 찾는다. 다른 방의 파일 ID를 넣어도 찾지 못하게 하려는 조회다. */
    Optional<StoredFile> findByIdAndRoomIdAndKind(Long id, Long roomId, StoredFile.Kind kind);
    Optional<StoredFile> findByIdAndOwnerUserId(long id, long ownerUserId);
}
