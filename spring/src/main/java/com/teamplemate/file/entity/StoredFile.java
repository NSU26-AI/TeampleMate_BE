package com.teamplemate.file.entity;

import com.teamplemate.shared.entity.BaseEntity;
import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "files")
public class StoredFile extends BaseEntity {
    public enum Kind { TIMETABLE, ASSIGNMENT, RUBRIC, RECORDING, REPORT }
    public enum State { UPLOADED, PROCESSING, READY, REJECTED }
    @Column(name = "owner_user_id", nullable = false) private long ownerUserId;
    @Column(name = "room_id") private Long roomId;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 30) private Kind kind;
    @Column(name = "storage_key", nullable = false, length = 500) private String storageKey;
    @Column(name = "original_name", nullable = false, length = 255) private String originalName;
    @Column(name = "mime_type", nullable = false, length = 100) private String mimeType;
    @Column(name = "size_bytes", nullable = false) private long sizeBytes;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private State state;
    @Column(name = "retention_until") private Instant retentionUntil;

    protected StoredFile() { }

    public static StoredFile timetable(long userId, String key, String name, String mime, long size) {
        StoredFile file = new StoredFile();
        file.ownerUserId = userId;
        file.kind = Kind.TIMETABLE;
        file.storageKey = key;
        file.originalName = name;
        file.mimeType = mime;
        file.sizeBytes = size;
        file.state = State.UPLOADED;
        return file;
    }
    public Kind kind() { return kind; }
    public String storageKey() { return storageKey; }
    public String originalName() { return originalName; }
    public String mimeType() { return mimeType; }
    public long sizeBytes() { return sizeBytes; }
    public boolean availableAt(Instant now) {
        return state != State.REJECTED && (retentionUntil == null || retentionUntil.isAfter(now));
    }
}
