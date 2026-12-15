/*
 * 회의 녹음 파일을 묻는 포트. 파일은 A 도메인(file) 소유라 meeting은 이 포트로만 접근한다.
 *
 * 누가 부르나: RecordingProcessService(검증), RecordingPipeline(AI 서버가 받을 URL).
 * 무엇을 부르나: 인터페이스만 있다. 구현은 file/port의 RecordingFileAdapter다.
 */
package com.teamplemate.meeting.port;

import java.time.Duration;
import java.util.Optional;

public interface RecordingFilePort {

    /** 같은 방의 RECORDING 파일이 이 ID로 있는지. 다른 방, 다른 종류, 없음은 모두 false라 존재 여부가 드러나지 않는다. */
    boolean existsRecording(long roomId, long fileId);

    /**
     * AI 서버가 녹음을 받을 짧은 수명의 다운로드 URL. 저장 경로(storage_key)는 밖으로 나가지 않는다.
     * URL은 로그, 응답, DB에 남기지 않는다.
     *
     * @return 같은 방의 RECORDING 파일이 없으면 빈 값
     */
    Optional<String> presignedUrl(long roomId, long fileId, Duration ttl);
}
