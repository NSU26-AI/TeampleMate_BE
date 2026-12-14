/*
 * 기여 리포트 조회(A082), 본인 설명 수정(A083), 본인 확인(A084) 유스케이스.
 *
 * 누가 부르나: ReportController.
 * 무엇을 부르나: ReportRoomPort(탈퇴자 포함 본인 팀원 ID, 활성 팀원 목록), RoomClockPort(방 기준 지금),
 *   ReportSnapshotRepository·ReportConfirmationRepository, ReportAssembler(응답 조립).
 *
 * 요청자 판정: ReportRoomPort.subjectMemberId로 탈퇴(LEFT)한 본인까지 팀원 ID를 찾고, activeMemberIds에 들어 있으면 ACTIVE다.
 * 팀원이었던 적이 없으면 403이다. CurrentMemberPort는 예외로 흐름을 정하게 되어 트랜잭션을 망가뜨리므로 쓰지 않는다.
 * 접근 규칙:
 *   - 조회(GET): ACTIVE는 확인 대상이 아니어도 읽는다. LEFT는 확인 대상(required_member_ids)일 때만 읽고 아니면 404(존재 은닉).
 *   - 설명·확인(PUT): 확인 대상만 가능하다. 대상이 아닌 ACTIVE는 403, 대상이 아닌 LEFT는 404(Ruling 11).
 *   - URL의 roomId와 스냅샷의 room_id가 다르면 404. 구성원 확인이 먼저라 비구성원은 리포트 존재를 알 수 없다.
 *
 * 모든 변경은 report_snapshots 행을 SELECT ... FOR UPDATE로 잠그고 시작한다. 마지막 두 확인이 동시에 와도
 * 한 요청씩 순서대로 "전원 확인" 판단과 READY 전이를 하므로 READY는 한 번만 일어난다.
 * 본문은 JsonNode로 받아 미정의 필드·누락·null을 직접 400으로 거절한다(ReportService.create 선례).
 */
package com.teamplemate.report.service;

import com.teamplemate.report.dto.Report;
import com.teamplemate.report.dto.ReportConfirm;
import com.teamplemate.report.dto.ReportExplanation;
import com.teamplemate.report.entity.ReportConfirmation;
import com.teamplemate.report.entity.ReportSnapshot;
import com.teamplemate.report.entity.ReportStatus;
import com.teamplemate.report.repository.ReportConfirmationRepository;
import com.teamplemate.report.repository.ReportSnapshotRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.ReportRoomPort;
import com.teamplemate.shared.port.RoomClockPort;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

@Service
public class ReportConfirmService {

    private static final int MAX_EXPLANATION = 500;
    private static final Set<String> EXPLANATION_FIELDS = Set.of("contentHash", "explanation");
    private static final Set<String> CONFIRM_FIELDS = Set.of("contentHash");

    private final ReportRoomPort rooms;
    private final RoomClockPort clock;
    private final ReportSnapshotRepository snapshots;
    private final ReportConfirmationRepository confirmations;
    private final ReportAssembler assembler;

    public ReportConfirmService(ReportRoomPort rooms, RoomClockPort clock,
            ReportSnapshotRepository snapshots, ReportConfirmationRepository confirmations,
            ReportAssembler assembler) {
        this.rooms = rooms;
        this.clock = clock;
        this.snapshots = snapshots;
        this.confirmations = confirmations;
        this.assembler = assembler;
    }

    /** 요청자 정보. active는 CurrentMemberPort로 구성원임이 확인된 경우다. */
    private record Requester(long memberId, boolean active) {
    }

    /**
     * A082. ACTIVE 멤버 또는 해당 스냅샷의 확인 대상(탈퇴 포함)만 읽는다.
     *
     * @throws ApiException FORBIDDEN(방과 무관), RESOURCE_NOT_FOUND(없음, 다른 방, 대상 아닌 LEFT)
     */
    @Transactional(readOnly = true)
    public Report get(String roomIdValue, String reportIdValue) {
        long roomId = id(roomIdValue);
        long reportId = id(reportIdValue);
        Requester requester = requester(roomId);
        ReportSnapshot report = snapshots.findByRoomIdAndId(roomId, reportId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (!requester.active() && !report.getRequiredMemberIds().contains(requester.memberId())) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        return assembler.assemble(report, confirmations.findByReportId(reportId));
    }

    /**
     * A083. 본인 설명을 저장하고 본인 확인을 취소한다. READY였다면 확인 대기로 되돌린다(Ruling 10).
     *
     * @throws ApiException VALIDATION_ERROR, FORBIDDEN, RESOURCE_NOT_FOUND, INVALID_STATE, VERSION_CONFLICT
     */
    @Transactional
    public Report explain(String roomIdValue, String reportIdValue, JsonNode body) {
        long roomId = id(roomIdValue);
        long reportId = id(reportIdValue);
        Requester requester = requester(roomId);
        // 잘못된 본문이 행 잠금을 잡지 않게 형식 검증(400)을 잠금보다 먼저 한다
        ReportExplanation request = explanation(body);
        ReportSnapshot report = lockedSubjectReport(roomId, reportId, requester);
        requireChangeable(report, request.contentHash());

        Instant now = clock.roomNow(roomId);
        ReportConfirmation mine = myRow(report, requester.memberId());
        mine.explain(request.explanation(), report.getContentHash());
        // 설명이 바뀌면 이미 한 확인은 무효다. 반드시 explain과 함께 취소한다(Task 1 이월)
        mine.cancelConfirmation();
        confirmations.save(mine);
        // 전원 확인된 READY였다면 그 조건이 깨졌으므로 확인 대기로 되돌린다
        report.reopen(now);
        return assembler.assemble(report, confirmations.findByReportId(reportId));
    }

    /**
     * A084. 본인 확인을 기록하고 전원이 확인했으면 READY로 바꾼다. 같은 사람의 재확인은 멱등이다.
     *
     * @throws ApiException VALIDATION_ERROR, FORBIDDEN, RESOURCE_NOT_FOUND, INVALID_STATE, VERSION_CONFLICT
     */
    @Transactional
    public Report confirm(String roomIdValue, String reportIdValue, JsonNode body) {
        long roomId = id(roomIdValue);
        long reportId = id(reportIdValue);
        Requester requester = requester(roomId);
        // 잘못된 본문이 행 잠금을 잡지 않게 형식 검증(400)을 잠금보다 먼저 한다
        ReportConfirm request = confirmBody(body);
        ReportSnapshot report = lockedSubjectReport(roomId, reportId, requester);
        requireChangeable(report, request.contentHash());

        Instant now = clock.roomNow(roomId);
        ReportConfirmation mine = myRow(report, requester.memberId());
        // 재확인이면 처음 확인한 시각을 유지한다(멱등)
        if (mine.getConfirmedAt() == null) {
            mine.confirm(now);
        }
        confirmations.save(mine);

        // 행을 잠근 상태에서 판단하므로 동시에 온 마지막 두 확인 중 나중 요청만 "전원 확인"을 본다
        List<ReportConfirmation> rows = confirmations.findByReportId(reportId);
        Set<Long> confirmed = rows.stream().filter(c -> c.getConfirmedAt() != null)
                .map(ReportConfirmation::getMemberId).collect(Collectors.toSet());
        if (report.getStatus() == ReportStatus.AWAITING_CONFIRMATIONS
                && confirmed.containsAll(report.getRequiredMemberIds())) {
            report.markReady(now);
        }
        return assembler.assemble(report, rows);
    }

    // 요청자를 판정한다. CurrentMemberPort.require는 부르지 않는다: 실제 어댑터는 이 서비스의 트랜잭션에 참여하므로
    // 그 FORBIDDEN을 잡아 삼키면 전역 트랜잭션이 rollback-only가 되어 커밋 때 500이 난다(예외로 흐름을 정하지 않는다).
    // 대신 탈퇴자까지 찾는 subjectMemberId 하나로 팀원 ID를 얻고, ACTIVE 여부는 활성 팀원 목록에 있는지로 본다.
    // 로그인하지 않았으면 포트가 UNAUTHENTICATED를 던지고, 이 방 팀원이었던 적이 없으면 FORBIDDEN이다
    private Requester requester(long roomId) {
        long memberId = rooms.subjectMemberId(roomId).orElseThrow(() -> new ApiException(ErrorCode.FORBIDDEN));
        return new Requester(memberId, rooms.activeMemberIds(roomId).contains(memberId));
    }

    // 행을 잠그고 읽은 뒤 확인 대상인지 본다. 대상이 아닌 LEFT는 404, 대상이 아닌 ACTIVE는 403
    private ReportSnapshot lockedSubjectReport(long roomId, long reportId, Requester requester) {
        ReportSnapshot report = snapshots.findForUpdate(roomId, reportId)
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        if (!report.getRequiredMemberIds().contains(requester.memberId())) {
            throw new ApiException(requester.active() ? ErrorCode.FORBIDDEN : ErrorCode.RESOURCE_NOT_FOUND);
        }
        return report;
    }

    // 설명·확인이 가능한 상태인지(확인 대기 또는 READY) 보고, 본인이 본 해시가 현재 집계본과 같은지 본다
    private static void requireChangeable(ReportSnapshot report, String contentHash) {
        if (report.getStatus() != ReportStatus.AWAITING_CONFIRMATIONS && report.getStatus() != ReportStatus.READY) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        if (!report.getContentHash().equals(contentHash)) {
            throw new ApiException(ErrorCode.VERSION_CONFLICT);
        }
    }

    // 본인 확인 행. 없으면 만든다(UNIQUE report_id+member_id는 스냅샷 행 잠금이 직렬화한다)
    private ReportConfirmation myRow(ReportSnapshot report, long memberId) {
        return confirmations.findByReportId(report.getId()).stream().filter(c -> c.getMemberId() == memberId)
                .findFirst().orElseGet(() -> ReportConfirmation.of(report.getId(), memberId, report.getContentHash()));
    }

    private static ReportExplanation explanation(JsonNode body) {
        requireFields(body, EXPLANATION_FIELDS);
        String hash = text(body.get("contentHash"));
        String explanation = text(body.get("explanation"));
        if (explanation.length() > MAX_EXPLANATION) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        return new ReportExplanation(hash, explanation);
    }

    private static ReportConfirm confirmBody(JsonNode body) {
        requireFields(body, CONFIRM_FIELDS);
        return new ReportConfirm(text(body.get("contentHash")));
    }

    // 본문이 객체이고 정의된 필드만 정확히 갖는지 본다
    private static void requireFields(JsonNode body, Set<String> fields) {
        if (body == null || !body.isObject() || body.size() != fields.size()) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        for (String name : body.propertyNames()) {
            if (!fields.contains(name)) {
                throw new ApiException(ErrorCode.VALIDATION_ERROR);
            }
        }
    }

    // null이거나 문자열이 아니면 400
    private static String text(JsonNode node) {
        if (node == null || !node.isString()) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        return node.asString();
    }

    private static long id(String value) {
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
