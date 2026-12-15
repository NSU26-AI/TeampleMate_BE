package com.teamplemate.file.service;

import com.teamplemate.file.entity.StoredFile;
import com.teamplemate.file.port.ObjectStoragePort;
import com.teamplemate.file.repository.FileRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.CurrentMemberPort;
import com.teamplemate.user.service.UserService;
import java.io.IOException;
import java.time.Clock;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class FileContentService {
    private final FileRepository files;
    private final UserService users;
    private final ObjectStoragePort storage;
    private final Clock clock;
    private final CurrentMemberPort members;

    public FileContentService(FileRepository files, UserService users, ObjectStoragePort storage, Clock clock,
            CurrentMemberPort members) {
        this.files = files;
        this.users = users;
        this.storage = storage;
        this.clock = clock;
        this.members = members;
    }

    @Transactional(readOnly = true)
    public Metadata metadata(long userId, String rawId) {
        long fileId = id(rawId);
        users.requireActive(userId);
        var file = files.findById(fileId).orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (file.kind() == StoredFile.Kind.TIMETABLE) {
            if (file.ownerUserId() != userId) throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        } else if (file.roomId() != null && (file.kind() == StoredFile.Kind.RECORDING
                || file.kind() == StoredFile.Kind.ASSIGNMENT || file.kind() == StoredFile.Kind.RUBRIC)) {
            members.require(file.roomId());
        } else {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        if (!file.availableAt(clock.instant())) throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        if (file.originalName().codePoints().anyMatch(Character::isISOControl)) {
            throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        return new Metadata(file.originalName(), file.sizeBytes(), file.storageKey());
    }

    public ObjectStoragePort.StoredObject open(Metadata metadata) {
        var object = storage.open(metadata.storageKey());
        if (object == null) throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        if (object.sizeBytes() != metadata.sizeBytes()) {
            try { object.close(); } catch (IOException ignored) { }
            throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        return object;
    }

    private static long id(String value) {
        try {
            if (value == null || !value.matches("[1-9][0-9]{0,18}")) throw new NumberFormatException();
            return Long.parseLong(value);
        } catch (NumberFormatException ex) { throw new ApiException(ErrorCode.VALIDATION_ERROR); }
    }

    public record Metadata(String name, long sizeBytes, String storageKey) {
        @Override public String toString() { return "FileContentMetadata[redacted]"; }
    }
}
