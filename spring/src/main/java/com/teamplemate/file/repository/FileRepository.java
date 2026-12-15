package com.teamplemate.file.repository;

import com.teamplemate.file.entity.StoredFile;
import org.springframework.data.jpa.repository.JpaRepository;

public interface FileRepository extends JpaRepository<StoredFile, Long> { }
