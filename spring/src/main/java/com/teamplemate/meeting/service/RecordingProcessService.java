/*
 * 녹음 정리 시작(A048). 검증하고, 작업을 만들고, 회의를 PROCESSING으로 바꾼 뒤, 커밋이 끝나면 비동기 파이프라인에 넘긴다.
 *
 * 누가 부르나: RecordingController.
 * 무엇을 부르나: meeting 저장소, RecordingFilePort, MeetingJobPort, RecordingPipeline, IdempotencyService.
 *
 * 검증 순서(방 구성원 확인은 컨트롤러가 먼저 한다): 회의가 이 방의 것인가(404) -> 회의가 SCHEDULED인가(409) -> 회의록이 아직 없는가(409)
 * -> 같은 방의 RECORDING 파일인가(404, 존재를 숨긴다) -> 참석 예정자 전원이 녹음에 동의했는가(409, PRD F-07).
 * 같은 Idempotency-Key 재요청은 검증 없이 처음의 202 응답을 그대로 돌려준다(작업을 또 만들지 않는다).
 */
package com.teamplemate.meeting.service;

import com.teamplemate.meeting.dto.Accepted;
import com.teamplemate.meeting.dto.FileInput;
import com.teamplemate.meeting.entity.Meeting;
import com.teamplemate.meeting.entity.MeetingParticipant;
import com.teamplemate.meeting.entity.MeetingStatus;
import com.teamplemate.meeting.port.MeetingJobPort;
import com.teamplemate.meeting.port.RecordingFilePort;
import com.teamplemate.meeting.repository.MeetingMinutesRepository;
import com.teamplemate.meeting.repository.MeetingParticipantRepository;
import com.teamplemate.meeting.repository.MeetingRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.idempotency.IdempotencyService;
import com.teamplemate.shared.idempotency.IdempotentResponse;
import com.teamplemate.room.entity.Room;
import com.teamplemate.room.port.RoomPhasePort;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class RecordingProcessService {

    private static final Logger log = LoggerFactory.getLogger(RecordingProcessService.class);

    /** 실행기 대기열이 가득 차 시작하지 못했을 때 작업에 남기는 공개 오류 코드(명세 1절: 잠시 후 재시도할 외부 장애). */
    static final String SERVER_BUSY = ErrorCode.DEPENDENCY_UNAVAILABLE.name();

    private final MeetingRepository meetings;
    private final MeetingParticipantRepository participants;
    private final MeetingMinutesRepository minutes;
    private final RecordingFilePort files;
    private final MeetingJobPort jobs;
    private final RecordingPipeline pipeline;
    private final IdempotencyService idempotency;
    private final TransactionTemplate transaction;
    // 제출 실패 처리용. 호출 시점(afterCommit)의 트랜잭션과 분리된 새 트랜잭션을 연다
    private final TransactionTemplate requiresNew;
    private final RoomPhasePort roomPhases;

    public RecordingProcessService(MeetingRepository meetings, MeetingParticipantRepository participants,
            MeetingMinutesRepository minutes, RecordingFilePort files, MeetingJobPort jobs, RecordingPipeline pipeline, IdempotencyService idempotency,
            PlatformTransactionManager manager, RoomPhasePort roomPhases) {
        this.meetings = meetings;
        this.participants = participants;
        this.minutes = minutes;
        this.files = files;
        this.jobs = jobs;
        this.pipeline = pipeline;
        this.idempotency = idempotency;
        this.transaction = new TransactionTemplate(manager);
        this.requiresNew = new TransactionTemplate(manager);
        this.requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.roomPhases = roomPhases;
    }

    /**
     * @param userId 요청자의 사용자 ID(작업 소유자). 방 구성원 확인은 호출자가 이미 했다
     * @return 202와 작업 정보. 같은 키의 재요청이면 처음 응답
     * @throws ApiException RESOURCE_NOT_FOUND(이 방의 회의나 파일이 아님), INVALID_STATE(SCHEDULED가 아니거나 회의록이 이미 있거나 미동의자 있음),
     *                      IDEMPOTENCY_KEY_REUSED, DEPENDENCY_UNAVAILABLE(작업 기록소를 쓸 수 없음)
     */
    public IdempotentResponse<Accepted> start(long roomId, long meetingId, long userId, String key, FileInput input) {
        long fileId = Long.parseLong(input.fileId());
        String scope = idempotency.scope("user:" + userId, "POST",
                "/api/v1/rooms/" + roomId + "/meetings/" + meetingId + "/recording-processes");
        // 바깥 트랜잭션 하나로 감싸, 멱등 기록과 업무 변경이 함께 커밋되고 afterCommit 훅도 이 트랜잭션에 붙게 한다
        return transaction.execute(status -> idempotency.execute(scope, key, input, Accepted.class,
                () -> begin(roomId, meetingId, userId, fileId)));
    }

    private IdempotentResponse<Accepted> begin(long roomId, long meetingId, long userId, long fileId) {
        Meeting meeting = meetings.findByIdAndRoomId(meetingId, roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (meeting.getStatus() != MeetingStatus.SCHEDULED) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        // 이미 회의록(사람이 수동으로 쓴 것 포함)이 있으면 AI를 돌려도 저장 단계에서 거절되어 비용만 든다. 미리 막는다
        if (minutes.existsByMeetingId(meetingId)) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        // 다른 방, 다른 종류, 없는 파일을 구분하지 않고 404 하나로 답한다(존재 여부를 숨긴다)
        if (!files.existsRecording(roomId, fileId)) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        // 참석 예정자가 없으면 "전원 동의"를 증명할 수 없으므로 거절한다. 한 명이라도 미동의여도 거절한다
        List<MeetingParticipant> invited = participants.findByMeetingIdOrderById(meetingId);
        if (invited.isEmpty() || invited.stream().anyMatch(p -> p.getRecordingConsentAt() == null)) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }

        // 회의를 먼저 바꾸고 즉시 반영한다: 동시에 시작한 다른 요청이 있으면 버전 충돌이 여기서 나서 작업이 남지 않는다
        meeting.startProcessing(fileId);
        meetings.saveAndFlush(meeting);
        roomPhases.advanceTo(roomId, Room.Phase.PROCESSING);
        long jobId = jobs.create(userId, roomId, meetingId);

        // 커밋 전에 제출하면 파이프라인이 아직 보이지 않는 PROCESSING 상태를 읽을 수 있다. 커밋 뒤에 제출한다
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                submit(jobId, meetingId, roomId, fileId);
            }
        });
        return new IdempotentResponse<>(202, Accepted.queued(jobId));
    }

    // 202는 이미 정해졌으므로 제출 실패는 응답이 아니라 작업 실패로 알린다(대기열 포화 등)
    private void submit(long jobId, long meetingId, long roomId, long fileId) {
        try {
            pipeline.run(jobId, meetingId, roomId, fileId);
        } catch (RuntimeException e) {
            log.warn("회의 정리 제출 실패 jobId={} meetingId={} error={}", jobId, meetingId, e.getClass().getSimpleName());
            // afterCommit 콜백은 이미 커밋이 끝난 트랜잭션 안에서 돈다. 여기서 바로 abort하면 jobs.fail이 그 트랜잭션에
            // 합류해 기록되지 않을 수 있으므로, 새 트랜잭션(REQUIRES_NEW)을 열어 그 안에서 실패 처리를 한다
            requiresNew.executeWithoutResult(status -> pipeline.abort(jobId, meetingId, fileId, SERVER_BUSY));
        }
    }
}
