/*
 * 기여 리포트 유스케이스. 지금은 A081 스냅샷 생성만 있다(PRD F-16).
 *
 * 누가 부르나: ReportController.
 * 무엇을 부르나: CurrentMemberPort(방장 확인), ReportRoomPort(방 이름·단계·시간대·활성 팀원),
 *   RoomClockPort(방 기준 지금), TaskEventHistoryService(업무 이력), MeetingAttendancePort(회의 참석, A 소유),
 *   ReportAssembler(응답 조립, 닉네임), IdempotencyService(멱등), ContributionAggregator·ReportHasher(순수 정책).
 *
 * 검증 순서: 방장 확인(403) -> 방 단계 확인(409 INVALID_STATE, 데모 방은 건너뜀) -> 본문 검증(400) -> 멱등 실행.
 * 권한이 형식보다 먼저인 이유는 방장이 아닌 사람에게 본문 규칙을 알려 주지 않기 위해서다(DemoAdvanceService 선례).
 *
 * 멱등 콜백 안에서 하는 일(모두 한 트랜잭션이다): 방 단위 잠금 -> 이전 최신 버전 SUPERSEDED -> 이력·참석 읽기 ->
 *   집계 -> 해시 -> 저장 -> 응답.
 *   - 회의 포트 호출을 콜백 안에 둔 근거: IdempotencyService는 "외부 HTTP처럼 되돌릴 수 없는 효과"만 콜백 밖에 두라고 한다.
 *     회의 참석 조회는 읽기 전용이라 되돌릴 일이 없고, 503 예외가 콜백을 빠져나가면 멱등 기록과 이전 버전의
 *     SUPERSEDED 전환이 함께 롤백되어 "부분 저장"이 없다(같은 키로 다시 시도도 가능). 반대로 콜백 앞에서 읽으면
 *     같은 키 재요청이 저장된 응답을 돌려줄 수 있는데도 불필요하게 회의 서비스를 불러 503이 날 수 있다.
 *     또 방 잠금 뒤에 읽으므로 집계한 사실이 버전 번호와 같은 시점의 것이다.
 */
package com.teamplemate.report.service;

import com.teamplemate.report.dto.Report;
import com.teamplemate.report.dto.ReportInput;
import com.teamplemate.report.entity.ReportSnapshot;
import com.teamplemate.report.port.AttendanceFact;
import com.teamplemate.report.port.MeetingAttendancePort;
import com.teamplemate.report.repository.ReportSnapshotRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.idempotency.IdempotencyService;
import com.teamplemate.shared.idempotency.IdempotentResponse;
import com.teamplemate.shared.port.CurrentMemberPort;
import com.teamplemate.shared.port.ReportRoomPort;
import com.teamplemate.shared.port.RoomClockPort;
import com.teamplemate.task.entity.TaskEventKind;
import com.teamplemate.task.service.TaskEventFact;
import com.teamplemate.task.service.TaskEventHistoryService;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

@Service
public class ReportService {

    /** 리포트를 만들 수 있는 방 단계(계획 "새로 정한 것" 2). */
    private static final Set<String> WRAP_UP_PHASES = Set.of("WRAP_UP", "CLOSED");
    private static final Set<String> INPUT_FIELDS = Set.of("courseName", "periodStart", "periodEnd");

    private final CurrentMemberPort currentMember;
    private final ReportRoomPort rooms;
    private final RoomClockPort clock;
    private final TaskEventHistoryService history;
    private final MeetingAttendancePort meetings;
    private final ReportAssembler assembler;
    private final ReportSnapshotRepository snapshots;
    private final IdempotencyService idempotency;
    private final JdbcTemplate jdbc;
    // 순수 정책 클래스라 상태가 없다. 스프링 빈으로 만들지 않고 직접 쓴다
    private final ContributionAggregator aggregator = new ContributionAggregator();
    private final ReportHasher hasher = new ReportHasher();

    public ReportService(CurrentMemberPort currentMember, ReportRoomPort rooms, RoomClockPort clock,
            TaskEventHistoryService history, MeetingAttendancePort meetings, ReportAssembler assembler,
            ReportSnapshotRepository snapshots, IdempotencyService idempotency, JdbcTemplate jdbc) {
        this.currentMember = currentMember;
        this.rooms = rooms;
        this.clock = clock;
        this.history = history;
        this.meetings = meetings;
        this.assembler = assembler;
        this.snapshots = snapshots;
        this.idempotency = idempotency;
        this.jdbc = jdbc;
    }

    /**
     * A081. 순서: 방장 확인(403) -> phase 확인(409 INVALID_STATE) -> 본문 검증(400) -> 멱등 실행.
     *
     * @param roomIdValue URL의 방 ID 문자열
     * @param body        요청 본문 원본(방장 403이 형식 400보다 먼저 나가도록 원본으로 받는다)
     * @param key         Idempotency-Key
     * @throws ApiException FORBIDDEN, INVALID_STATE, VALIDATION_ERROR, IDEMPOTENCY_KEY_REUSED,
     *                      DEPENDENCY_UNAVAILABLE(회의 서비스에 닿지 않음)
     */
    public IdempotentResponse<Report> create(String roomIdValue, JsonNode body, String key) {
        long roomId = roomId(roomIdValue);
        long memberId = requireOwner(roomId);
        // 주의: 방 단계 확인은 멱등 콜백 밖이라, 같은 키로 다시 보낸 요청은 저장된 응답이 있어도
        // 그 사이 방 단계가 마무리를 벗어났다면 409 INVALID_STATE가 날 수 있다(단계가 먼저라는 검증 순서의 결과)
        // 데모 방은 단계 확인을 건너뛴다: 방 단계를 마무리로 올리는 화면이 아직 없어서(PUT /rooms/{id}/phase는 있으나
        // FE가 부르지 않는다) 시연 때 리포트에 닿을 방법이 없다. 일반 방은 PRD대로 마무리 단계에서만 만든다.
        ReportRoomPort.RoomFacts room = rooms.room(roomId);
        if (!room.demo() && !WRAP_UP_PHASES.contains(room.phase())) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        ReportInput input = input(body);

        return idempotency.execute(
                idempotency.scope("member:" + memberId, "POST", "/api/v1/rooms/" + roomId + "/reports"),
                key, input, Report.class, () -> {
                    requireOwner(roomId); // 콜백은 새 트랜잭션이므로 권한을 한 번 더 확인한다
                    return new IdempotentResponse<>(201, createVersion(roomId, input));
                });
    }

    /** 멱등 트랜잭션 안에서 새 버전 하나를 만든다. */
    private Report createVersion(long roomId, ReportInput input) {
        // 같은 방의 동시 생성이 같은 버전 번호를 쓰지 않게 방 단위로 직렬화한다.
        // 방 행은 A 소유라 건드리지 않고, 첫 버전(잠글 행이 아직 없음)도 막으려고 트랜잭션 advisory 잠금을 쓴다
        jdbc.queryForObject("select pg_advisory_xact_lock(hashtextextended(?, 0))::text",
                String.class, "report_snapshots:" + roomId);

        ReportRoomPort.RoomFacts room = rooms.room(roomId);
        ZoneId zone = room.zone();
        Instant snapshotAt = clock.roomNow(roomId);
        // 이후 순서가 곧 응답 순서이고 해시 입력 순서이므로 팀원 ID를 오름차순으로 고정한다
        List<Long> memberIds = rooms.activeMemberIds(roomId).stream().sorted().toList();

        // 이전 최신 버전은 확인·설명(ReportConfirmService)과 같은 행 잠금(SELECT ... FOR UPDATE)으로 처음부터 한 번에 읽는다.
        // 일반 조회로 먼저 읽으면 1차 캐시에 낡은 값이 남아, 동시에 온 마지막 확인이 READY로 바꾼 결과와 엇갈릴 수 있다.
        // 잠금 순서는 방 advisory 잠금 -> 행 잠금이고, 확인 쪽은 행 잠금만 잡으므로 교착이 없다
        var previous = snapshots.findLatestForUpdate(roomId);
        int version = previous.map(p -> p.getVersion() + 1).orElse(1);
        previous.ifPresent(p -> p.supersede(snapshotAt));

        // 회의 포트가 503이면 여기서 예외가 나가 위 supersede와 멱등 기록이 함께 롤백된다
        List<AttendanceFact> attendance = meetings.attendance(roomId,
                input.periodStart().atStartOfDay(zone).toInstant(),
                input.periodEnd().plusDays(1).atStartOfDay(zone).toInstant());
        List<TaskEventFact> events = history.eventsOfRoom(roomId);
        // 집계 대상은 활성 팀원 + 이력에 담당자·넘긴 사람으로 나온 팀원(이미 탈퇴한 사람의 기록도 남기려는 것)이다.
        // 확인 대상(required_member_ids)은 활성 팀원만이다
        List<MemberRecord> records = aggregator.aggregate(events, attendance, withHistoryMembers(memberIds, events),
                input.periodStart(), input.periodEnd(), zone);

        // 설명은 스냅샷에 넣지 않는다(본인 설명은 report_confirmations에 따로 저장). 그래서 해시도 설명과 무관하다
        Map<String, Object> hashed = new LinkedHashMap<>();
        hashed.put("courseName", input.courseName());
        hashed.put("teamName", room.name());
        hashed.put("periodStart", input.periodStart().toString());
        hashed.put("periodEnd", input.periodEnd().toString());
        hashed.put("requiredMemberIds", memberIds);
        hashed.put("members", records.stream().map(ReportService::memberMap).toList());
        String contentHash = hasher.hash(hashed);

        // 저장본에는 해시 입력에 더해 만든 시각을 둔다(응답 snapshotAt의 근거. 해시에는 넣지 않는다)
        Map<String, Object> stored = new LinkedHashMap<>(hashed);
        stored.put("snapshotAt", snapshotAt.toString());
        ReportSnapshot saved = snapshots.save(
                ReportSnapshot.create(roomId, version, stored, contentHash, memberIds, snapshotAt));

        // 조회 API와 같은 조립기로 응답을 만든다(확인 행이 아직 없으므로 설명 null, 확인 false)
        return assembler.assemble(saved, List.of());
    }

    // 활성 팀원 ID에 업무 이력(ASSIGNED, HANDED_OVER)의 행위자와 payload의 담당자·이전 담당자 ID를 합쳐 정렬한다
    private static List<Long> withHistoryMembers(List<Long> active, List<TaskEventFact> events) {
        Set<Long> ids = new TreeSet<>(active);
        for (TaskEventFact e : events) {
            if (e.kind() != TaskEventKind.ASSIGNED && e.kind() != TaskEventKind.HANDED_OVER) {
                continue;
            }
            if (e.actorMemberId() != null) {
                ids.add(e.actorMemberId());
            }
            for (String field : List.of("assigneeMemberId", "previousAssigneeMemberId")) {
                if (e.payload().get(field) instanceof Number n) {
                    ids.add(n.longValue());
                }
            }
        }
        return List.copyOf(ids);
    }

    // 멤버 한 명의 집계를 해시·저장용 Map으로 바꾼다. 숫자는 모두 Long/Integer 목록과 정수라 직렬화가 흔들리지 않는다
    private static Map<String, Object> memberMap(MemberRecord r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("memberId", r.memberId());
        m.put("initialTaskIds", r.initialTaskIds());
        m.put("receivedTaskIds", r.receivedTaskIds());
        m.put("completedOnTimeTaskIds", r.completedOnTimeTaskIds());
        m.put("completedLateTaskIds", r.completedLateTaskIds());
        m.put("handedOverTaskIds", r.handedOverTaskIds());
        m.put("attendedMeetings", r.attendedMeetings());
        m.put("totalMeetings", r.totalMeetings());
        m.put("evidenceEventIds", r.evidenceEventIds());
        return m;
    }

    private long requireOwner(long roomId) {
        var member = currentMember.require(roomId);
        if (!member.owner()) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
        return member.memberId();
    }

    // 본문은 courseName(빈 값 아님), periodStart, periodEnd(yyyy-MM-dd) 세 필드뿐이다. 그 밖의 필드와 기간 역전은 거절한다
    private static ReportInput input(JsonNode body) {
        if (body == null || !body.isObject() || body.size() != INPUT_FIELDS.size()) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        for (String name : body.propertyNames()) {
            if (!INPUT_FIELDS.contains(name)) {
                throw new ApiException(ErrorCode.VALIDATION_ERROR);
            }
        }
        JsonNode course = body.get("courseName");
        if (course == null || !course.isString() || course.asString().isBlank()) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        LocalDate start = date(body.get("periodStart"));
        LocalDate end = date(body.get("periodEnd"));
        if (start.isAfter(end)) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        return new ReportInput(course.asString(), start, end);
    }

    private static LocalDate date(JsonNode node) {
        if (node == null || !node.isString()) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        try {
            return LocalDate.parse(node.asString());
        } catch (DateTimeParseException e) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
    }

    private static long roomId(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,18}")) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
    }
}
