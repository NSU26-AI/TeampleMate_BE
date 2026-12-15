/*
 * RecordingFilePort의 구현. 방과 종류까지 맞는 녹음 파일만 찾아 존재 확인과 presigned URL 발급을 한다.
 *
 * 누가 부르나: meeting 도메인(RecordingProcessService, RecordingPipeline)이 포트를 통해 부른다.
 * 무엇을 부르나: FileRepository(file 도메인 자기 저장소), ObjectStoragePort.
 */
package com.teamplemate.file.port;

import com.teamplemate.file.entity.StoredFile;
import com.teamplemate.file.repository.FileRepository;
import com.teamplemate.meeting.port.RecordingFilePort;
import java.time.Duration;
import java.util.Optional;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class RecordingFileAdapter implements RecordingFilePort {

    private final FileRepository files;
    private final ObjectStoragePort storage;

    public RecordingFileAdapter(FileRepository files, ObjectStoragePort storage) {
        this.files = files;
        this.storage = storage;
    }

    @Override
    @Transactional(readOnly = true)
    public boolean existsRecording(long roomId, long fileId) {
        return files.findByIdAndRoomIdAndKind(fileId, roomId, StoredFile.Kind.RECORDING).isPresent();
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<String> presignedUrl(long roomId, long fileId, Duration ttl) {
        return files.findByIdAndRoomIdAndKind(fileId, roomId, StoredFile.Kind.RECORDING)
                .map(file -> storage.presignGet(file.storageKey(), ttl));
    }
}
