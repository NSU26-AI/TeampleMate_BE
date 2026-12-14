package com.teamplemate.file.service;

import com.teamplemate.file.dto.FileResponse;
import com.teamplemate.file.entity.StoredFile;
import com.teamplemate.file.port.ObjectStoragePort;
import com.teamplemate.file.repository.FileRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.idempotency.IdempotencyService;
import com.teamplemate.shared.idempotency.IdempotentResponse;
import com.teamplemate.user.service.UserService;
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
    private final IdempotencyService idempotency;
    private final TransactionTemplate transaction;

    public TimetableUploadService(FileRepository files, ObjectStoragePort storage, UserService users,
            IdempotencyService idempotency, PlatformTransactionManager manager) {
        this.files = files;
        this.storage = storage;
        this.users = users;
        this.idempotency = idempotency;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public IdempotentResponse<FileResponse> upload(long userId, String key, String kind, String roomId, MultipartFile file) {
        users.requireActive(userId);
        if (!"TIMETABLE".equals(kind)) {
            if (List.of("ASSIGNMENT", "RUBRIC", "RECORDING").contains(kind)) {
                throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
            }
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        if (roomId != null) throw new ApiException(ErrorCode.INVALID_FIELD_COMBINATION);
        var image = TimetableImage.read(file);
        var fingerprint = new Fingerprint(kind, image.name(), image.mimeType(), image.content().length, image.sha256());
        var objectKey = new AtomicReference<String>();
        var attempted = new AtomicBoolean();
        try {
            return transaction.execute(status -> {
                var response = idempotency.execute(idempotency.scope("user:" + userId, "POST", "/api/v1/files"),
                        key, fingerprint, FileResponse.class, () -> {
                            users.requireActive(userId);
                            String storageKey = "timetables/" + UUID.randomUUID();
                            var stored = files.saveAndFlush(StoredFile.timetable(userId, storageKey,
                                    image.name(), image.mimeType(), image.content().length));
                            objectKey.set(storageKey);
                            return new IdempotentResponse<>(201, new FileResponse(stored.getId().toString(), kind,
                                    image.name(), image.mimeType(), image.content().length, "UPLOADED"));
                        });
                if (objectKey.get() != null) {
                    storage.requireConfigured();
                    attempted.set(true);
                    storage.put(objectKey.get(), image.mimeType(), image.content());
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

    private record Fingerprint(String kind, String name, String mimeType, long sizeBytes, String sha256) { }
}
