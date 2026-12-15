package com.teamplemate.file.service;

import com.teamplemate.file.entity.StoredFile;
import com.teamplemate.file.port.ObjectStoragePort;
import com.teamplemate.file.repository.FileRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.user.service.UserService;
import java.io.IOException;
import java.time.Clock;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TimetableSourceService {
    private static final long LIMIT = 10 * 1024 * 1024;
    private final FileRepository files;
    private final ObjectStoragePort storage;
    private final UserService users;
    private final Clock clock;

    public TimetableSourceService(FileRepository files, ObjectStoragePort storage, UserService users, Clock clock) {
        this.files = files; this.storage = storage; this.users = users; this.clock = clock;
    }

    @Transactional(readOnly = true)
    public Source describe(long userId, long fileId) {
        users.requireActive(userId);
        var file = files.findByIdAndOwnerUserId(fileId, userId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (file.kind() != StoredFile.Kind.TIMETABLE || !file.availableAt(clock.instant())) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        if (file.sizeBytes() <= 0 || file.sizeBytes() > LIMIT
                || !Set.of("image/png", "image/jpeg").contains(file.mimeType())) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        return new Source(file.storageKey(), file.mimeType(), file.sizeBytes());
    }

    public byte[] read(Source source) {
        try (var object = storage.open(source.key())) {
            if (object == null || object.sizeBytes() != source.size()) throw new IOException();
            byte[] bytes = object.stream().readNBytes((int) source.size() + 1);
            if (bytes.length != source.size()) throw new IOException();
            return bytes;
        } catch (IOException | RuntimeException ex) {
            throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
    }

    public record Source(String key, String mimeType, long size) {
        @Override public String toString() { return "TimetableSource[redacted]"; }
    }
}
