package com.teamplemate.file.port;

import com.teamplemate.assignment.port.AssignmentSourcePort;
import com.teamplemate.file.entity.StoredFile;
import com.teamplemate.file.repository.FileRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.time.Clock;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class AssignmentSourceAdapter implements AssignmentSourcePort {
    private static final long FILE_LIMIT = 20L * 1024 * 1024;
    private static final long TOTAL_LIMIT = 40L * 1024 * 1024;
    private final FileRepository files;
    private final ObjectStoragePort storage;
    private final Clock clock;
    public AssignmentSourceAdapter(FileRepository files, ObjectStoragePort storage, Clock clock) {
        this.files = files; this.storage = storage; this.clock = clock;
    }

    @Override
    @Transactional(readOnly = true)
    public void requireAvailable(long roomId, List<Long> fileIds) {
        for (var source : describe(roomId, fileIds)) { }
    }

    @Override
    @Transactional(readOnly = true)
    public List<SourceFile> read(long roomId, List<Long> fileIds) {
        var result = new ArrayList<SourceFile>();
        long total = 0;
        for (var file : describe(roomId, fileIds)) {
            total = Math.addExact(total, file.sizeBytes());
            if (total > TOTAL_LIMIT) throw new ApiException(ErrorCode.FILE_TOO_LARGE);
            try (var object = storage.open(file.storageKey())) {
                if (object == null || object.sizeBytes() != file.sizeBytes()) throw new IOException();
                byte[] bytes = object.stream().readNBytes(Math.toIntExact(file.sizeBytes()) + 1);
                if (bytes.length != file.sizeBytes()) throw new IOException();
                result.add(new SourceFile(file.kind() == StoredFile.Kind.RUBRIC ? "RUBRIC" : "ASSIGNMENT",
                        file.mimeType(), bytes));
            } catch (IOException | RuntimeException ex) {
                if (ex instanceof ApiException api) throw api;
                throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
            }
        }
        return List.copyOf(result);
    }

    private List<StoredFile> describe(long roomId, List<Long> fileIds) {
        if (fileIds == null || fileIds.size() > 4 || fileIds.stream().distinct().count() != fileIds.size()) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        var result = new ArrayList<StoredFile>();
        long total = 0;
        for (long id : fileIds) {
            var file = files.findByIdAndRoomIdAndKind(id, roomId, StoredFile.Kind.ASSIGNMENT)
                    .or(() -> files.findByIdAndRoomIdAndKind(id, roomId, StoredFile.Kind.RUBRIC))
                    .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
            if (!file.availableAt(clock.instant())) throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
            if (file.sizeBytes() <= 0 || file.sizeBytes() > FILE_LIMIT
                    || !List.of("application/pdf", "image/png", "image/jpeg").contains(file.mimeType())) {
                throw new ApiException(ErrorCode.UNSUPPORTED_FILE_TYPE);
            }
            total = Math.addExact(total, file.sizeBytes());
            if (total > TOTAL_LIMIT) throw new ApiException(ErrorCode.FILE_TOO_LARGE);
            result.add(file);
        }
        return result;
    }
}
