/*
 * 회의록 확인·할 일 생성(A051).
 *
 * 누가 부르나: MinutesController. 방 구성원 확인은 컨트롤러가 먼저 하고, 방장(OWNER) 확인은 여기서 한다.
 * 무엇을 부르나: meeting 저장소, TaskCreationService(task 도메인의 서비스만 부른다), RoomClockPort,
 *               IdempotencyService, ApplicationEventPublisher.
 *
 * 한 트랜잭션에서 하는 일(IdempotencyService가 감싼 트랜잭션에 모두 합류한다):
 *  1. 회의록을 읽고 상태(확정이면 INVALID_STATE)와 version(다르면 VERSION_CONFLICT)을 확인한다.
 *  2. 후보 키를 검증한다(없는 키, 중복 키, 확인·연결 양쪽에 있는 키는 400).
 *  2-1. 회의가 SCHEDULED이면 COMPLETED로 바꾼다(수동 입력 경로). 취소된 회의는 INVALID_STATE로 거절한다.
 *  3. 회의록을 먼저 확정하고 즉시 반영(flush)한다. 같은 version을 든 동시 요청은 여기서 한쪽이 낙관적 락으로 막혀
 *     (409) 할 일이 두 벌 생기지 않는다. RecordingProcessService, MinutesService.update와 같은 방식이다.
 *  4. 확인한 후보를 TaskCreationService.createFromMinutes로 넘겨 할 일을 만든다(이 호출이 MINUTES_READY 실행도 만든다).
 *  5. 결정을 확정하고 MinutesConfirmedEvent를 발행한다.
 */
package com.teamplemate.meeting.service;

import com.teamplemate.meeting.dto.MinutesConfirm;
import com.teamplemate.meeting.dto.MinutesResponse;
import com.teamplemate.meeting.entity.Decision;
import com.teamplemate.meeting.entity.Meeting;
import com.teamplemate.meeting.entity.MeetingMinutes;
import com.teamplemate.meeting.entity.MinutesState;
import com.teamplemate.meeting.repository.DecisionRepository;
import com.teamplemate.meeting.repository.MeetingMinutesRepository;
import com.teamplemate.meeting.repository.MeetingRepository;
import com.teamplemate.meeting.entity.MeetingSpeaker;
import com.teamplemate.meeting.port.RoomMemberPort;
import com.teamplemate.meeting.repository.MeetingSpeakerRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.idempotency.IdempotencyService;
import com.teamplemate.shared.idempotency.IdempotentResponse;
import com.teamplemate.shared.port.CurrentMemberPort.CurrentMember;
import com.teamplemate.shared.port.RoomClockPort;
import com.teamplemate.room.entity.Room;
import com.teamplemate.room.port.RoomPhasePort;
import com.teamplemate.task.service.TaskAssignmentService;
import com.teamplemate.task.service.TaskCreationService;
import com.teamplemate.task.service.TaskCreationService.ExistingTaskLink;
import com.teamplemate.task.service.TaskCreationService.MinutesCandidate;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

@Service
public class MinutesConfirmService {

    /**
     * 확정 때 만드는 할 일에 쓰는 합성 작업 ID의 부호. createFromMinutes는 "작업 ID + 후보 키"로 중복 생성을 막는데,
     * 회의록 확정은 jobs 행이 없다. 실제 jobs ID(양수)와 겹치지 않도록 회의 ID를 음수로 바꿔 쓴다(문서에 없어 새로 정한 값).
     * 같은 회의는 같은 값이므로 재시도·동시 확정이 UNIQUE 제약에 걸려 한 벌만 만들어진다.
     */
    private static final long SYNTHETIC_JOB_SIGN = -1L;

    /** 후보에 추정 시간이 없을 때의 기본값(분). 문서에 없어 새로 정했다. 할 일 추정은 최소 1분 이상이어야 한다. */
    static final int DEFAULT_ESTIMATED_MINUTES = 60;

    /** 후보에 마감일이 없을 때 회의 종료 시각에서 더하는 일수. 문서에 없어 새로 정했다(일주일 뒤). */
    static final int DEFAULT_DUE_DAYS = 7;

    /** AI가 준 마감일(날짜)을 시각으로 바꿀 때 그날의 끝 시각. 그날 안에는 마감이 지나지 않게 한다. */
    private static final LocalTime END_OF_DAY = LocalTime.of(23, 59, 59);

    private final MeetingRepository meetings;
    private final MeetingMinutesRepository minutes;
    private final DecisionRepository decisions;
    private final MeetingSpeakerRepository speakers;
    private final TaskCreationService tasks;
    private final TaskAssignmentService assignments;
    private final RoomClockPort clock;
    private final IdempotencyService idempotency;
    private final ApplicationEventPublisher events;
    private final RoomMemberPort roomMembers;
    private final RoomPhasePort roomPhases;

    public MinutesConfirmService(MeetingRepository meetings, MeetingMinutesRepository minutes,
            DecisionRepository decisions, MeetingSpeakerRepository speakers, TaskCreationService tasks,
            TaskAssignmentService assignments, RoomClockPort clock, IdempotencyService idempotency, ApplicationEventPublisher events,
            RoomMemberPort roomMembers, RoomPhasePort roomPhases) {
        this.meetings = meetings;
        this.minutes = minutes;
        this.decisions = decisions;
        this.speakers = speakers;
        this.tasks = tasks;
        this.assignments = assignments;
        this.clock = clock;
        this.idempotency = idempotency;
        this.events = events;
        this.roomMembers = roomMembers;
        this.roomPhases = roomPhases;
    }

    /**
     * @param key Idempotency-Key. 같은 키·같은 본문이면 처음 응답을 그대로 돌려주고, 본문이 다르면 거절한다
     * @return 200과 확정된 회의록
     * @throws ApiException FORBIDDEN(방장 아님), RESOURCE_NOT_FOUND(이 방의 회의가 아니거나 회의록 없음, 또는
     *                      연결한 업무가 이 방의 것이 아님), INVALID_STATE(이미 확정, 취소된 회의), VERSION_CONFLICT(version 다름 또는
     *                      동시 확정에서 늦음), VALIDATION_ERROR(후보 키 오류, 후보 값 오류), IDEMPOTENCY_KEY_REUSED
     */
    public IdempotentResponse<MinutesResponse> confirm(long roomId, long meetingId, CurrentMember actor, String key,
            MinutesConfirm request) {
        // 권한은 멱등 처리보다 먼저 확인한다(IdempotencyService 규칙: 인증·권한 확인 뒤 호출)
        if (!actor.owner()) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
        String scope = idempotency.scope("member:" + actor.memberId(), "PUT",
                "/api/v1/rooms/" + roomId + "/meetings/" + meetingId + "/minutes/confirmation");
        return idempotency.execute(scope, key, request, MinutesResponse.class,
                () -> new IdempotentResponse<>(200, doConfirm(roomId, meetingId, actor.memberId(), request)));
    }

    private MinutesResponse doConfirm(long roomId, long meetingId, long actorMemberId, MinutesConfirm request) {
        Meeting meeting = meetings.findByIdAndRoomId(meetingId, roomId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        MeetingMinutes target = minutes.findByMeetingId(meetingId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        // 확정된 뒤에는 version이 올라가 있으므로 상태를 먼저 본다. 다른 키로 다시 보낸 확정은 INVALID_STATE다
        if (target.getState() != MinutesState.DRAFT) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        if (target.getVersion() != request.version()) {
            throw new ApiException(ErrorCode.VERSION_CONFLICT);
        }

        Map<String, Map<String, Object>> byKey = candidatesByKey(target);
        validateKeys(request, byKey.keySet());

        // 회의록을 먼저 확정하고 반영한다. 같은 version을 든 동시 요청의 늦은 쪽은 UPDATE가 0행이라 409가 되어
        // 아래 할 일 생성까지 가지 못한다. confirm()이 상태·확정자·시각을 함께 바꾼다(ck_minutes_confirm)
        Instant now = clock.roomNow(roomId);
        // 수동 입력 경로의 회의는 아직 SCHEDULED라 COMPLETED로 바꾼다(출석·통계·고충 근거에 잡히게). 취소된 회의는 여기서 거절된다
        meeting.completeOnConfirmation(now);
        roomPhases.advanceTo(roomId, Room.Phase.IN_PROGRESS);
        target.confirm(actorMemberId, now);
        minutes.flush();

        ZoneId zone = clock.roomZone(roomId);
        // 자원 화자 -> 팀원 연결에 쓸 화자 매핑(speakerKey -> memberId). 매핑 안 된 화자(member_id null)는 넣지 않는다
        Map<String, Long> memberBySpeaker = new LinkedHashMap<>();
        for (MeetingSpeaker speaker : speakers.findByMeetingIdOrderById(meetingId)) {
            if (speaker.getMemberId() != null) {
                memberBySpeaker.put(speaker.getSpeakerKey(), speaker.getMemberId());
            }
        }
        // 담당 후보 포트(A 도메인)를 못 쓰면 자원자 제안을 만들 수 없다. createFromMinutes 안에서 터지면 확정 전체가
        // rollback-only가 되므로, 호출 전에 미리 확인해 쓸 수 없으면 모든 후보의 자원자를 비운다(할 일만 만들고 확정은 성공).
        // 제안이 없는 할 일은 MINUTES_READY 실행이 맡는다. 점검은 트랜잭션 밖 메서드라 예외가 확정을 오염시키지 않는다
        boolean canPropose = assignments.isCandidateSourceAvailable(roomId);
        List<MinutesCandidate> accepted = new ArrayList<>();
        for (String candidateKey : request.acceptedCandidateKeys()) {
            MinutesCandidate candidate = toCandidate(byKey.get(candidateKey), meeting, now, zone, roomId, memberBySpeaker);
            accepted.add(canPropose ? candidate : withoutVolunteer(candidate));
        }
        List<ExistingTaskLink> links = request.existingTaskLinks().stream()
                .map(link -> new ExistingTaskLink(link.candidateKey(), Long.parseLong(link.taskId()))).toList();
        tasks.createFromMinutes(roomId, meetingId, request.version(), SYNTHETIC_JOB_SIGN * meetingId,
                actorMemberId, accepted, links);

        List<Decision> meetingDecisions = decisions.findByMeetingIdOrderById(meetingId);
        meetingDecisions.forEach(Decision::confirm);
        // 구독자는 아직 없다. 확정된 회의록의 색인(Task 9)이 이 이벤트를 받는다
        events.publishEvent(new MinutesConfirmedEvent(meetingId, roomId));
        return MinutesResponse.of(target, meetingDecisions, speakers.findByMeetingIdOrderById(meetingId));
    }

    // 자원자만 지운 사본. record는 불변이라 나머지 값을 그대로 옮겨 새로 만든다
    private static MinutesCandidate withoutVolunteer(MinutesCandidate c) {
        return new MinutesCandidate(c.candidateKey(), c.title(), c.description(), null, c.dueAt(), c.requiredSkills(),
                c.estimatedMinutes(), c.stepTexts(), c.rubricItemIds());
    }

    // 회의록의 후보를 키로 찾을 수 있게 모은다. 저장된 후보 키는 AI가 정했고 서로 달라야 하지만, 겹치면 앞의 것을 쓴다
    private static Map<String, Map<String, Object>> candidatesByKey(MeetingMinutes target) {
        Map<String, Map<String, Object>> byKey = new LinkedHashMap<>();
        for (Map<String, Object> candidate : target.getTaskCandidates()) {
            if (candidate.get("candidateKey") != null) {
                byKey.putIfAbsent(String.valueOf(candidate.get("candidateKey")), candidate);
            }
        }
        return byKey;
    }

    // "중복키 거절"(openapi): 모든 키는 회의록에 있어야 하고, 한 키는 확인과 연결 중 한 곳에 한 번만 나올 수 있다
    private static void validateKeys(MinutesConfirm request, Set<String> known) {
        Set<String> seen = new HashSet<>();
        List<String> all = new ArrayList<>(request.acceptedCandidateKeys());
        request.existingTaskLinks().forEach(link -> all.add(link.candidateKey()));
        for (String candidateKey : all) {
            if (!known.contains(candidateKey)) {
                throw new ApiException(ErrorCode.VALIDATION_ERROR, "회의록에 없는 후보 키입니다.");
            }
            if (!seen.add(candidateKey)) {
                throw new ApiException(ErrorCode.VALIDATION_ERROR, "후보 키가 중복되었습니다.");
            }
        }
    }

    // jsonb 후보를 task 도메인의 입력으로 바꾼다. 비어 있는 값은 위 상수의 기본값으로 채운다(보고서 "새로 정한 것")
    private MinutesCandidate toCandidate(Map<String, Object> c, Meeting meeting, Instant now, ZoneId zone,
            long roomId, Map<String, Long> memberBySpeaker) {
        String title = c.get("title") == null ? null : String.valueOf(c.get("title"));
        List<String> steps = strings(c.get("stepTexts"));
        if (steps.isEmpty() && title != null) {
            // 할 일은 완료 단계가 1개 이상이어야 한다. AI가 단계를 주지 않았으면 제목을 한 단계로 쓴다
            steps = List.of(title);
        }
        int minutesToSpend = c.get("estimatedMinutes") instanceof Number n && n.intValue() > 0
                ? n.intValue() : DEFAULT_ESTIMATED_MINUTES;
        return new MinutesCandidate(String.valueOf(c.get("candidateKey")), title,
                c.get("description") == null ? null : String.valueOf(c.get("description")),
                volunteer(c, roomId, memberBySpeaker), dueAt(c.get("dueAt"), meeting, now, zone), strings(c.get("requiredSkills")),
                minutesToSpend, steps, ids(c.get("rubricItemIds")));
    }

    /**
     * 후보의 자원자 팀원을 정한다. 후보에 volunteerMemberId가 직접 있으면 그 값이 우선이고, 없으면 volunteerSpeakerKey를
     * 이 회의의 화자 매핑에서 찾는다. 화자가 매핑되지 않았거나(UNMAPPED) 매핑된 팀원이 방의 활성 구성원이 아니면
     * 자원자 없음(null)으로 둔다. 후자를 걸러 두는 이유: task 쪽 proposeToVolunteer가 나간 구성원을 거절하면
     * 확정 전체가 롤백되기 때문이다. 자원자가 없으면 MINUTES_READY 실행이 담당을 제안한다.
     */
    private Long volunteer(Map<String, Object> c, long roomId, Map<String, Long> memberBySpeaker) {
        Long direct = id(c.get("volunteerMemberId"));
        if (direct != null) {
            return direct;
        }
        Object speakerKey = c.get("volunteerSpeakerKey");
        Long mapped = speakerKey == null ? null : memberBySpeaker.get(String.valueOf(speakerKey));
        return mapped != null && roomMembers.isActiveMember(roomId, mapped) ? mapped : null;
    }

    // 마감일(YYYY-MM-DD)은 방 시간대의 그날 23:59:59로, 없으면 회의 종료(없으면 확정 시각)에서 7일 뒤의 같은 현지 시각으로 한다
    private static Instant dueAt(Object value, Meeting meeting, Instant now, ZoneId zone) {
        if (value != null) {
            try {
                return LocalDate.parse(String.valueOf(value)).atTime(END_OF_DAY).atZone(zone).toInstant();
            } catch (DateTimeParseException e) {
                // 형식이 틀린 값은 없는 것으로 보고 기본값을 쓴다
            }
        }
        Instant base = meeting.getEndsAt() != null ? meeting.getEndsAt() : now;
        return base.atZone(zone).plusDays(DEFAULT_DUE_DAYS).toInstant();
    }

    private static List<String> strings(Object value) {
        return value instanceof List<?> list ? list.stream().map(String::valueOf).toList() : List.of();
    }

    private static Long id(Object value) {
        return value == null ? null : parseId(value);
    }

    private static List<Long> ids(Object value) {
        return value instanceof List<?> list ? list.stream().map(MinutesConfirmService::parseId).toList() : List.of();
    }

    private static Long parseId(Object value) {
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (NumberFormatException e) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR, "후보의 ID 값이 올바르지 않습니다.");
        }
    }
}
