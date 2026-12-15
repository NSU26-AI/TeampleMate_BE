package com.teamplemate.file.service;

import com.teamplemate.file.dto.FileResponse;
import com.teamplemate.file.entity.StoredFile;
import com.teamplemate.file.port.ObjectStoragePort;
import com.teamplemate.file.repository.FileRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.idempotency.IdempotencyService;
import com.teamplemate.shared.idempotency.IdempotentResponse;
import com.teamplemate.shared.port.CurrentMemberPort;
import com.teamplemate.user.service.UserService;
import java.time.Year;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

@Service
public class TimetableUploadService {
    private static final Logger log = LoggerFactory.getLogger(TimetableUploadService.class);
    private final FileRepository files;
    private final ObjectStoragePort storage;
    private final UserService users;
    private final CurrentMemberPort currentMember;
    private final IdempotencyService idempotency;
    private final TransactionTemplate transaction;

    public TimetableUploadService(FileRepository files, ObjectStoragePort storage, UserService users,
            CurrentMemberPort currentMember, IdempotencyService idempotency, PlatformTransactionManager manager) {
        this.files = files;
        this.storage = storage;
        this.users = users;
        this.currentMember = currentMember;
        this.idempotency = idempotency;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public IdempotentResponse<FileResponse> upload(long userId, String key, String kind, String roomId, MultipartFile file) {
        users.requireActive(userId);
        boolean recording = "RECORDING".equals(kind);
        boolean assignment = "ASSIGNMENT".equals(kind) || "RUBRIC".equals(kind);
        if (!recording && !assignment && !"TIMETABLE".equals(kind)) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        // 시간표는 방에 속하지 않고, 녹음은 반드시 방에 속한다(files 테이블 CHECK와 같은 규칙)
        Long room = null;
        if (recording) {
            if (roomId == null) throw new ApiException(ErrorCode.VALIDATION_ERROR);
            try { room = Long.parseLong(roomId); }
            catch (NumberFormatException ex) { throw new ApiException(ErrorCode.VALIDATION_ERROR); }
            // 방 구성원이 아니면 room 도메인 포트가 403을 던진다. 파일 본문을 읽기 전에 먼저 확인한다
            currentMember.require(room);
        } else if (assignment) {
            if (roomId == null) throw new ApiException(ErrorCode.VALIDATION_ERROR);
            try { room = Long.parseLong(roomId); }
            catch (NumberFormatException ex) { throw new ApiException(ErrorCode.VALIDATION_ERROR); }
            currentMember.require(room);
        } else if (roomId != null) {
            throw new ApiException(ErrorCode.INVALID_FIELD_COMBINATION);
        }
        String name, mimeType, sha256, prefix;
        byte[] content;
        if (recording) {
            var audio = RecordingAudio.read(file);
            name = audio.name(); mimeType = audio.mimeType(); content = audio.content(); sha256 = audio.sha256();
            prefix = "recordings/" + Year.now(ZoneOffset.UTC) + "/";
        } else if (assignment) {
            var document = AssignmentDocument.read(file);
            name = document.name(); mimeType = document.mimeType(); content = document.content(); sha256 = document.sha256();
            prefix = "assignments/" + room + "/";
        } else {
            var image = TimetableImage.read(file);
            name = image.name(); mimeType = image.mimeType(); content = image.content(); sha256 = image.sha256();
            prefix = "timetables/";
        }
        final Long roomKey = room;
        var fingerprint = new Fingerprint(kind, roomId, name, mimeType, content.length, sha256);
        var objectKey = new AtomicReference<String>();
        var attempted = new AtomicBoolean();
        try {
            return transaction.execute(status -> {
                var response = idempotency.execute(idempotency.scope("user:" + userId, "POST", "/api/v1/files"),
                        key, fingerprint, FileResponse.class, () -> {
                            users.requireActive(userId);
                            String storageKey = prefix + UUID.randomUUID();
                            var stored = files.saveAndFlush(recording
                                    ? StoredFile.recording(userId, roomKey, storageKey, name, mimeType, content.length)
                                    : assignment
                                            ? StoredFile.assignmentDocument(userId, roomKey,
                                                    "RUBRIC".equals(kind) ? StoredFile.Kind.RUBRIC : StoredFile.Kind.ASSIGNMENT,
                                                    storageKey, name, mimeType, content.length)
                                            : StoredFile.timetable(userId, storageKey, name, mimeType, content.length));
                            objectKey.set(storageKey);
                            return new IdempotentResponse<>(201, new FileResponse(stored.getId().toString(), kind,
                                    name, mimeType, content.length, "UPLOADED"));
                        });
                if (objectKey.get() != null) {
                    storage.requireConfigured();
                    attempted.set(true);
                    storage.put(objectKey.get(), mimeType, content);
                }
                return response;
            });
        } catch (RuntimeException ex) {
            if (attempted.get()) {
                try { storage.delete(objectKey.get()); }
                catch (RuntimeException cleanup) { log.warn("업로드 보상 정리에 실패했습니다. 비공개 객체 정리가 필요합니다."); }
            }
            throw ex;
        }
    }

    private record Fingerprint(String kind, String roomId, String name, String mimeType, long sizeBytes, String sha256) { }
}
