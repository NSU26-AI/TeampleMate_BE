/*
 * 회의록 조회(A049)와 수정(A050).
 *
 * 누가 부르나: MinutesController.
 * 무엇을 쓰나: meeting 도메인의 저장소, RoomClockPort(방 기준 현재 시각). 방장 여부는 호출자가 CurrentMember로 넘긴다.
 *
 * 이번 범위에서 만들지 않은 것: 문서(A050 규칙)의 "확정된 결정 수정 시 RAG 재색인"은 색인 기능(Task 9)에서,
 * "과거 근거 버전 보존"은 문서에 저장 구조가 없어 제외했다. 확정 뒤 수정은 INVALID_STATE로 막는다.
 */
package com.teamplemate.meeting.service;

import com.teamplemate.meeting.dto.MinutesPatch;
import com.teamplemate.meeting.dto.MinutesResponse;
import com.teamplemate.meeting.entity.Decision;
import com.teamplemate.meeting.entity.Meeting;
import com.teamplemate.meeting.entity.MeetingMinutes;
import com.teamplemate.meeting.entity.MeetingStatus;
import com.teamplemate.meeting.repository.DecisionRepository;
import com.teamplemate.meeting.repository.MeetingMinutesRepository;
import com.teamplemate.meeting.repository.MeetingRepository;
import com.teamplemate.meeting.repository.MeetingSpeakerRepository;
import com.teamplemate.meeting.repository.UtteranceRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.CurrentMemberPort.CurrentMember;
import com.teamplemate.shared.port.RoomClockPort;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MinutesService {

    private final MeetingRepository meetings;
    private final MeetingMinutesRepository minutes;
    private final DecisionRepository decisions;
    private final MeetingSpeakerRepository speakers;
    private final UtteranceRepository utterances;
    private final RoomClockPort clock;

    public MinutesService(MeetingRepository meetings, MeetingMinutesRepository minutes,
            DecisionRepository decisions, MeetingSpeakerRepository speakers, UtteranceRepository utterances,
            RoomClockPort clock) {
        this.meetings = meetings;
        this.minutes = minutes;
        this.decisions = decisions;
        this.speakers = speakers;
        this.utterances = utterances;
        this.clock = clock;
    }

    /**
     * A049. 방 구성원이면 누구나 본다(구성원 확인은 호출자).
     *
     * @throws ApiException RESOURCE_NOT_FOUND: 이 방의 회의가 아니거나 회의록이 아직 없을 때
     */
    @Transactional(readOnly = true)
    public MinutesResponse get(long roomId, long meetingId) {
        findMeeting(roomId, meetingId);
        MeetingMinutes found = minutes.findByMeetingId(meetingId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        return respond(found);
    }

    /**
     * A050. 요약을 바꾸고 결정 목록을 전체 교체한다. 회의록이 없으면 DRAFT v1을 새로 만든다(수동 입력 경로).
     *
     * @return 바뀐 뒤의 회의록(있던 회의록이면 version이 1 올라간다)
     * @throws ApiException FORBIDDEN(방장 아님), RESOURCE_NOT_FOUND(이 방의 회의가 아님),
     *                      VERSION_CONFLICT(version이 다름, 또는 처음 저장이 동시에 겹침),
     *                      INVALID_STATE(이미 확정됨),
     *                      VALIDATION_ERROR(이 회의에 없는 결정 id, 다른 회의의 근거 발언 id, 중복 id)
     */
    @Transactional
    public MinutesResponse update(long roomId, long meetingId, CurrentMember actor, MinutesPatch patch) {
        if (!actor.owner()) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
        Meeting meeting = findMeeting(roomId, meetingId);
        MeetingMinutes target = minutes.findByMeetingId(meetingId).orElse(null);
        if (target == null) {
            // 녹음 정리(A048)가 도는 중이면 파이프라인이 곧 회의록을 쓴다. 수동 첫 저장과 겹치면 한쪽이 실패하므로 거절한다
            if (meeting.getStatus() == MeetingStatus.PROCESSING) {
                throw new ApiException(ErrorCode.INVALID_STATE);
            }
            // 처음 저장: 요청의 version은 의미가 없어 무시하고 v1로 만든다. 동시에 두 요청이 오면 DB의 meeting_id
            // 유일 제약이 한쪽을 막으므로, 그 위반을 "다른 곳에서 먼저 저장함"(409)으로 알린다
            try {
                target = minutes.saveAndFlush(MeetingMinutes.draft(meetingId, patch.summary(), List.of()));
            } catch (DataIntegrityViolationException e) {
                // 회의록 유일 제약(uq_minutes_meeting) 위반만 "먼저 저장됨"이다. 다른 제약 위반은 진짜 오류이므로 그대로 던진다
                if (!violates(e, "uq_minutes_meeting")) {
                    throw e;
                }
                throw new ApiException(ErrorCode.VERSION_CONFLICT);
            }
        } else {
            if (target.getVersion() != patch.version()) {
                throw new ApiException(ErrorCode.VERSION_CONFLICT);
            }
            // 확정된 회의록이면 edit()이 INVALID_STATE를 던진다. 먼저 회의록 행을 갱신해 "UPDATE ... WHERE version =
            // 요청 version"을 확정한다. 같은 version을 든 두 요청 중 늦은 쪽은 영향받은 행이 0이라 낙관적 락 실패
            // (409 VERSION_CONFLICT)가 된다. 결정 삭제·삽입을 먼저 하면 늦은 요청이 새 version을 다시 읽어 통과하는 틈이 생긴다
            target.edit(patch.summary(), clock.roomNow(roomId));
            minutes.flush();
        }
        replaceDecisions(meetingId, patch.decisions());
        return respond(target);
    }

    // 결정 전체 교체. id가 있으면 수정, 없으면 추가, 요청에 없는 기존 결정은 삭제한다.
    // 검증(이 회의의 결정 id인지, 이 회의의 발언 id인지)이 모두 끝난 뒤에 쓰므로 400이면 아무것도 바뀌지 않는다
    private void replaceDecisions(long meetingId, List<MinutesPatch.Decision> requested) {
        Map<Long, Decision> existing = decisions.findByMeetingIdOrderById(meetingId).stream()
                .collect(Collectors.toMap(Decision::getId, Function.identity()));

        Set<Long> seen = new HashSet<>();
        Set<Long> sourceIds = new HashSet<>();
        for (MinutesPatch.Decision d : requested) {
            if (d.id() != null) {
                long id = Long.parseLong(d.id());
                if (!existing.containsKey(id) || !seen.add(id)) {
                    throw new ApiException(ErrorCode.VALIDATION_ERROR, "이 회의의 결정이 아니거나 중복된 id입니다.");
                }
            }
            d.sourceUtteranceIds().forEach(s -> sourceIds.add(Long.parseLong(s)));
        }
        // 근거 발언은 모두 이 회의의 발언이어야 한다. 조회 결과가 요청보다 적으면 다른 회의(또는 없는) 발언이 섞인 것이다
        if (!sourceIds.isEmpty()
                && utterances.findIdsByMeetingIdAndIdIn(meetingId, sourceIds).size() != sourceIds.size()) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "이 회의의 발언이 아닌 근거가 있습니다.");
        }

        for (MinutesPatch.Decision d : requested) {
            // 같은 근거 발언을 두 번 보내도 한 번만 저장한다
            List<Long> source = d.sourceUtteranceIds().stream().map(Long::parseLong).distinct().toList();
            if (d.id() != null) {
                existing.get(Long.parseLong(d.id())).edit(d.text(), d.status(), source);
            } else {
                decisions.save(Decision.of(meetingId, d.text(), d.status(), null, source));
            }
        }
        List<Decision> removed = existing.values().stream().filter(e -> !seen.contains(e.getId())).toList();
        Set<Long> removedIds = removed.stream().map(Decision::getId).collect(Collectors.toSet());
        // 지워질 결정을 conflicts_with_id로 가리키는 결정(남는 것과 함께 지워지는 것 모두)의 연결을 먼저 끊고 반영한다.
        // 그러지 않으면 FK(fk_decisions_conflict) 위반이나 삭제 순서에 따라 500이 난다
        for (Decision e : existing.values()) {
            if (e.getConflictsWithId() != null && removedIds.contains(e.getConflictsWithId())) {
                e.clearConflict();
            }
        }
        decisions.flush();
        decisions.deleteAll(removed);
        decisions.flush();
    }

    // 예외 원인 사슬 어디에든 제약 이름이 있으면 그 제약의 위반이다(드라이버가 메시지에 제약 이름을 싣는다)
    private static boolean violates(Throwable e, String constraint) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t.getMessage() != null && t.getMessage().contains(constraint)) {
                return true;
            }
        }
        return false;
    }

    private MinutesResponse respond(MeetingMinutes target) {
        return MinutesResponse.of(target, decisions.findByMeetingIdOrderById(target.getMeetingId()),
                speakers.findByMeetingIdOrderById(target.getMeetingId()));
    }

    private Meeting findMeeting(long roomId, long meetingId) {
        return meetings.findByIdAndRoomId(meetingId, roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
    }
}
