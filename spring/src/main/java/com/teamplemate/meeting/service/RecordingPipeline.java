/*
 * 녹음 정리 비동기 파이프라인: 변환 -> 전사 -> 추출 -> 저장.
 * @Async는 프록시로 동작하므로 self-invocation을 피해 별도 빈으로 둔다(spring.md, AgentRunWorker와 같은 이유).
 *
 * 누가 부르나: RecordingProcessService(커밋 뒤 run), 테스트(같은 스레드에서 execute).
 * 무엇을 부르나: MeetingJobPort(단계 표시), RecordingFilePort(다운로드 URL), AiMeetingClient, MemberNamePort, MinutesDraftWriter.
 *
 * 실패 처리: 어느 단계든 예외가 나면 작업을 FAILED로 닫고 회의를 SCHEDULED로 되돌린다. 회의록은 수동 입력(A050)으로 이어갈 수 있다.
 * 예외는 밖으로 던지지 않는다(받을 호출자가 없고, 작업이 RUNNING으로 방치된다).
 * 로그와 오류 코드에는 전사 원문, 프롬프트, presigned URL을 남기지 않는다: 예외 메시지에 섞일 수 있어 클래스 이름만 남긴다.
 */
package com.teamplemate.meeting.service;

import com.teamplemate.complaint.port.MemberNamePort;
import com.teamplemate.meeting.port.AiMeetingClient;
import com.teamplemate.meeting.port.ExtractedMinutes;
import com.teamplemate.meeting.port.MeetingJobPort;
import com.teamplemate.meeting.port.RecordingFilePort;
import com.teamplemate.meeting.port.Transcript;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

@Component
public class RecordingPipeline {

    private static final Logger log = LoggerFactory.getLogger(RecordingPipeline.class);

    /** 전사 요청이 녹음을 받는 데 필요한 시간만 허용한다(CLAUDE.md 8절: 짧은 TTL). */
    private static final Duration URL_TTL = Duration.ofMinutes(5);

    /** 예상하지 못한 내부 예외에 쓰는 공개 가능한 오류 코드(명세 1절 코드표). */
    static final String PROCESS_FAILED = ErrorCode.INTERNAL_ERROR.name();

    /** 발언이 하나도 없는 전사(무음이거나 인식 실패)라 회의록을 만들 수 없을 때. 명세 1절 코드표의 422 코드다. */
    static final String TRANSCRIPT_EMPTY = ErrorCode.NO_VALID_CONTENT.name();

    private final MeetingJobPort jobs;
    private final RecordingFilePort files;
    private final AiMeetingClient ai;
    private final MemberNamePort names;
    private final MinutesDraftWriter writer;

    public RecordingPipeline(MeetingJobPort jobs, RecordingFilePort files, AiMeetingClient ai, MemberNamePort names,
            MinutesDraftWriter writer) {
        this.jobs = jobs;
        this.files = files;
        this.ai = ai;
        this.names = names;
        this.writer = writer;
    }

    /** 비동기 진입점. 제한된 실행기(meetingProcessExecutor)에서 execute를 돌린다. */
    @Async("meetingProcessExecutor")
    public void run(long jobId, long meetingId, long roomId, long fileId) {
        execute(jobId, meetingId, roomId, fileId);
    }

    /** 같은 스레드에서 끝까지 돌린다. 어떤 예외도 밖으로 내보내지 않고 작업 실패로 기록한다. */
    public void execute(long jobId, long meetingId, long roomId, long fileId) {
        // 정리기가 이미 회의를 SCHEDULED로 되돌렸거나 다른 녹음으로 새 정리가 시작됐다면 이 실행은 낡았다.
        // 전사·추출(AI 비용)도, 회의록 쓰기도, 회의 상태 되돌리기도 하지 않고 이 작업만 닫는다
        try {
            if (!writer.isCurrentRun(meetingId, fileId)) {
                log.warn("낡은 회의 정리 실행을 건너뜀 jobId={} meetingId={}", jobId, meetingId);
                jobs.fail(jobId, ErrorCode.INVALID_STATE.name());
                return;
            }
        } catch (RuntimeException e) {
            log.warn("회의 정리 시작 확인 실패 jobId={} meetingId={} error={}", jobId, meetingId, e.getClass().getSimpleName());
            abort(jobId, meetingId, fileId, PROCESS_FAILED);
            return;
        }
        try {
            // 변환(FFmpeg)은 AI 서버가 전사 안에서 하므로 여기서는 단계 표시만 한다
            jobs.advance(jobId, MeetingJobPort.CONVERT);
            String url = files.presignedUrl(roomId, fileId, URL_TTL)
                    .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));

            jobs.advance(jobId, MeetingJobPort.STT);
            Transcript transcript = ai.transcribe(url);
            // 발언이 0개인 전사를 "성공"으로 처리하면 빈 회의록이 생기고 회의가 COMPLETED가 되어 다시 정리할 수 없다
            if (transcript.utterances().isEmpty()) {
                abort(jobId, meetingId, fileId, TRANSCRIPT_EMPTY);
                return;
            }

            jobs.advance(jobId, MeetingJobPort.EXTRACT);
            ExtractedMinutes extracted = ai.extract(transcript.utterances(), names.findAllNames(roomId));

            // 배분 후보는 추출 결과의 업무 후보로 저장한다. 실제 담당 제안은 확정된 회의록 기준이다(API 명세 A048)
            jobs.advance(jobId, MeetingJobPort.ASSIGN);
            writer.write(meetingId, roomId, fileId, transcript, extracted);

            jobs.succeed(jobId);
        } catch (RuntimeException e) {
            // 메시지를 남기지 않는다: 전사 원문이나 URL이 섞일 수 있다
            log.warn("회의 정리 실패 jobId={} meetingId={} error={}", jobId, meetingId, e.getClass().getSimpleName());
            abort(jobId, meetingId, fileId, e instanceof ApiException api ? api.code().name() : PROCESS_FAILED);
        }
    }

    /**
     * 작업을 FAILED로 닫고 회의를 SCHEDULED로 되돌린다. 둘 중 하나가 실패해도 다른 하나는 시도한다.
     * 실행기가 가득 차 시작하지 못한 작업도 이 메서드로 닫는다(RecordingProcessService).
     *
     * @param fileId    이 실행이 시작된 녹음 파일. 회의가 다른 녹음으로 정리 중이면 회의는 되돌리지 않는다
     * @param errorCode 사용자에게 공개 가능한 코드
     */
    public void abort(long jobId, long meetingId, long fileId, String errorCode) {
        try {
            writer.revert(meetingId, fileId);
        } catch (RuntimeException e) {
            log.error("회의 상태 복구 실패 meetingId={} error={}", meetingId, e.getClass().getSimpleName());
        }
        try {
            jobs.fail(jobId, errorCode);
        } catch (RuntimeException e) {
            log.error("작업 실패 기록 실패 jobId={} error={}", jobId, e.getClass().getSimpleName());
        }
    }
}
