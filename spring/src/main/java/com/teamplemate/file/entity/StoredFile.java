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

    /** 회의 녹음. 시간표와 달리 방에 속하므로 room_id가 필수다(files 테이블 CHECK). */
    public static StoredFile recording(long userId, long roomId, String key, String name, String mime, long size) {
        StoredFile file = timetable(userId, key, name, mime, size);
        file.kind = Kind.RECORDING;
        file.roomId = roomId;
        return file;
    }

    public static StoredFile assignmentDocument(long userId, long roomId, Kind kind, String key, String name,
            String mime, long size) {
        if (kind != Kind.ASSIGNMENT && kind != Kind.RUBRIC) throw new IllegalArgumentException("과제 파일 종류가 아닙니다.");
        StoredFile file = recording(userId, roomId, key, name, mime, size);
        file.kind = kind;
        return file;
    }

    public Kind kind() { return kind; }
    public long ownerUserId() { return ownerUserId; }
    public Long roomId() { return roomId; }
    /** 내부 전용: R2 객체 키. 공개 API 응답에 절대 넣지 않는다(presigned URL 발급 등 서버 내부에서만 쓴다). */
    public String storageKey() { return storageKey; }
    public String originalName() { return originalName; }
    public String mimeType() { return mimeType; }
    public long sizeBytes() { return sizeBytes; }
    public boolean availableAt(Instant now) {
        return state != State.REJECTED && (retentionUntil == null || retentionUntil.isAfter(now));
    }
}
