/*
 * 전사·추출 결과를 회의록 초안으로 저장한다. 화자, 발언, 결정, 회의록(DRAFT v1)과 회의 상태 전이가 한 트랜잭션이다.
 * 중간에 하나라도 실패하면 모두 되돌려 "회의록이 반쯤 남는" 일이 없다.
 *
 * 누가 부르나: RecordingPipeline(비동기 스레드). 트랜잭션은 여기서 시작하므로 호출자는 트랜잭션이 없어도 된다.
 * 무엇을 부르나: meeting 도메인 저장소, RoomClockPort(완료 시각).
 */
package com.teamplemate.meeting.service;

import com.teamplemate.meeting.entity.Decision;
import com.teamplemate.meeting.entity.DecisionStatus;
import com.teamplemate.meeting.entity.Meeting;
import com.teamplemate.meeting.entity.MeetingMinutes;
import com.teamplemate.meeting.entity.MeetingSpeaker;
import com.teamplemate.meeting.entity.MeetingStatus;
import com.teamplemate.meeting.entity.Utterance;
import com.teamplemate.meeting.port.ExtractedMinutes;
import com.teamplemate.meeting.port.Transcript;
import com.teamplemate.meeting.repository.DecisionRepository;
import com.teamplemate.meeting.repository.MeetingMinutesRepository;
import com.teamplemate.meeting.repository.MeetingRepository;
import com.teamplemate.meeting.repository.MeetingSpeakerRepository;
import com.teamplemate.meeting.repository.UtteranceRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.RoomClockPort;
import com.teamplemate.room.entity.Room;
import com.teamplemate.room.port.RoomPhasePort;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Component
public class MinutesDraftWriter {

    private final MeetingRepository meetings;
    private final MeetingSpeakerRepository speakers;
    private final UtteranceRepository utterances;
    private final DecisionRepository decisions;
    private final MeetingMinutesRepository minutes;
    private final RoomClockPort clock;
    private final RoomPhasePort roomPhases;

    public MinutesDraftWriter(MeetingRepository meetings, MeetingSpeakerRepository speakers,
            UtteranceRepository utterances, DecisionRepository decisions, MeetingMinutesRepository minutes,
            RoomClockPort clock, RoomPhasePort roomPhases) {
        this.meetings = meetings;
        this.speakers = speakers;
        this.utterances = utterances;
        this.decisions = decisions;
        this.minutes = minutes;
        this.clock = clock;
        this.roomPhases = roomPhases;
    }

    /**
     * 정리 결과를 저장하고 회의를 COMPLETED로 바꾼다.
     *
     * @param fileId 이 정리가 시작된 녹음 파일. 회의의 현재 녹음과 다르면 다른 작업이 이어받은 것이라 쓰지 않는다
     * @throws ApiException INVALID_STATE: 이미 회의록이 있거나(재처리가 덮어쓰지 않는다), 회의가 PROCESSING이 아니거나,
     *                      회의의 녹음 파일이 fileId와 다를 때(정리기가 되돌렸거나 새 작업이 시작된 경우),
     *                      RESOURCE_NOT_FOUND: 이 방의 회의가 아닐 때
     */
    @Transactional
    public void write(long meetingId, long roomId, long fileId, Transcript transcript, ExtractedMinutes extracted) {
        Meeting meeting = meetings.findByIdAndRoomId(meetingId, roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (!isProcessingFor(meeting, fileId)) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        // 회의록은 회의마다 하나다(DB UNIQUE). 사람이 이미 고친 회의록을 AI 결과로 덮어쓰지 않으려고 먼저 막는다
        if (minutes.existsByMeetingId(meetingId)) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }

        // 화자: 전사가 알려 준 목록과, 목록에 빠졌지만 발언에 나온 키를 모두 만든다. 팀원 연결은 A053 뒤라 UNMAPPED다
        Map<String, Long> speakerIds = new HashMap<>();
        for (Transcript.Speaker speaker : transcript.speakers()) {
            speakerIds.computeIfAbsent(speaker.key(),
                    key -> speakers.save(MeetingSpeaker.unmapped(meetingId, key)).getId());
        }

        // 발언: 순번은 1부터. 요청 배열의 위치(0-기반)와 저장된 id를 짝지어 두었다가 결정의 근거 번호를 바꾼다
        List<Long> utteranceIds = new ArrayList<>();
        int sequence = 1;
        for (Transcript.Utterance u : transcript.utterances()) {
            long speakerId = speakerIds.computeIfAbsent(u.speakerKey(),
                    key -> speakers.save(MeetingSpeaker.unmapped(meetingId, key)).getId());
            utteranceIds.add(utterances.save(Utterance.of(meetingId, speakerId, u.startMs(), u.endMs(), u.text(),
                    sequence++)).getId());
        }

        for (ExtractedMinutes.Decision d : extracted.decisions()) {
            decisions.save(Decision.of(meetingId, d.text(), toStatus(d.status()), null,
                    toIds(d.sourceUtteranceIndexes(), utteranceIds)));
        }

        minutes.save(MeetingMinutes.draft(meetingId, extracted.summary(), toCandidates(extracted.taskCandidates())));
        meeting.completeProcessing(clock.roomNow(roomId));
        roomPhases.advanceTo(roomId, Room.Phase.IN_PROGRESS);
    }

    /**
     * 정리가 실패했을 때 회의를 SCHEDULED로 되돌린다. PROCESSING이 아니거나(완료됐거나 다른 사정), 회의의 녹음 파일이
     * fileId와 다르면(이미 정리기가 되돌린 뒤 다른 녹음으로 새 정리가 시작된 경우) 건드리지 않는다. 늦게 끝난 옛 작업이
     * 새 작업의 PROCESSING을 되돌리면 안 되기 때문이다.
     * 새 트랜잭션이다: 실행기 거절처럼 호출자가 방금 커밋이 끝난 트랜잭션 안에서 부르는 경우에도 안전하다.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void revert(long meetingId, long fileId) {
        meetings.findById(meetingId).filter(m -> isProcessingFor(m, fileId)).ifPresent(Meeting::failProcessing);
    }

    /**
     * 파이프라인이 시작할 때 쓰는 확인. 회의가 PROCESSING이고 이 녹음(fileId)으로 정리 중일 때만 true다.
     * 아니면 정리기가 이미 되돌렸거나 다른 작업이 이어받은 것이라 이 실행은 아무것도 하지 않아야 한다.
     */
    @Transactional(readOnly = true)
    public boolean isCurrentRun(long meetingId, long fileId) {
        return meetings.findById(meetingId).filter(m -> isProcessingFor(m, fileId)).isPresent();
    }

    // 회의가 PROCESSING이면서 이 녹음 파일로 정리 중인가
    private static boolean isProcessingFor(Meeting meeting, long fileId) {
        return meeting.getStatus() == MeetingStatus.PROCESSING && Long.valueOf(fileId).equals(meeting.getRecordingFileId());
    }

    // AI가 모르는 결정 상태를 주면 그 결정만 미결(DEFERRED)로 둔다. 작업 전체를 실패시키지 않는다
    private static DecisionStatus toStatus(String status) {
        try {
            return DecisionStatus.valueOf(status);
        } catch (IllegalArgumentException | NullPointerException e) {
            return DecisionStatus.DEFERRED;
        }
    }

    // YYYY-MM-DD가 아니면 마감일을 모른다(null)로 둔다. 잘못된 날짜가 jsonb로 들어가 이후 확정에서 터지지 않게 한다
    private static String toDueAt(String dueAt) {
        if (dueAt == null) {
            return null;
        }
        try {
            return LocalDate.parse(dueAt).toString();
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    // 인덱스(요청 배열의 0-기반 위치)를 발언 id로 바꾼다. 범위 밖 번호는 버린다(AI가 틀린 번호를 줘도 저장은 막히지 않는다)
    private static List<Long> toIds(List<Integer> indexes, List<Long> utteranceIds) {
        List<Long> ids = new ArrayList<>();
        if (indexes != null) {
            for (Integer index : indexes) {
                if (index != null && index >= 0 && index < utteranceIds.size()) {
                    ids.add(utteranceIds.get(index));
                }
            }
        }
        return ids;
    }

    // 업무 후보 jsonb. null 값도 키를 남겨야 하므로 Map.of 대신 LinkedHashMap을 쓴다
    private static List<Map<String, Object>> toCandidates(List<ExtractedMinutes.TaskCandidate> candidates) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (ExtractedMinutes.TaskCandidate c : candidates) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("candidateKey", c.candidateKey());
            m.put("existingTaskId", null);
            m.put("title", c.title());
            m.put("description", c.description() == null ? "" : c.description());
            // 화자와 팀원의 연결(A053) 전이라 자원자 팀원은 비워 두고, AI가 준 자원 화자 구분 코드를 함께 남긴다.
            // 확정 때(MinutesConfirmService) 이 코드를 meeting_speakers 매핑으로 팀원에 연결한다.
            // volunteerSpeakerKey는 내부 저장용이라 MinutesResponse(openapi)에는 내보내지 않는다
            m.put("volunteerMemberId", null);
            m.put("volunteerSpeakerKey", c.volunteerSpeakerKey());
            m.put("dueAt", toDueAt(c.dueAt()));
            m.put("requiredSkills", c.requiredSkills() == null ? List.of() : c.requiredSkills());
            // 0 이하는 의미 없는 추정이라 모른다(null)로 둔다
            m.put("estimatedMinutes", c.estimatedMinutes() != null && c.estimatedMinutes() > 0 ? c.estimatedMinutes() : null);
            m.put("stepTexts", c.stepTexts() == null ? List.of() : c.stepTexts());
            m.put("rubricItemIds", List.of());
            result.add(m);
        }
        return result;
    }
}
