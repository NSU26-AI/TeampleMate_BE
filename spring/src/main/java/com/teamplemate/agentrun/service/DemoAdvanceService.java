/*
 * A089 데모 시간 이동 유스케이스(PRD F-17). 데모 방의 가상 시각을 days일 옮기고, 그 사이 트리거를 시간순으로 실행한다.
 * 이슈 #149: next()는 days 대신 "가장 가까운 예정 시각"(DemoNextEventPolicy)으로 옮기고 같은 방식으로 실행한다.
 * 이동·트리거 실행 본문(advanceTo 계열)은 advance와 next가 공유한다.
 *
 * 누가 부르나: DemoAdvanceController, DemoNextController.
 * 무엇을 부르나: CurrentMemberPort(방장 확인), DemoClockPort(데모 여부·시각 이동), RoomClockPort·RoomSettingsPort(현재 시각·시간대·배치 시각),
 *              DemoStops(정거장), AgentRunService(정기 점검 실행 생성), ComplaintBatchService(고충 배치), IdempotencyService(멱등), VoteCloser(투표 마감).
 *
 * 순서(검증 순서도 이 순서다): 방장 확인(403) -> 데모 방 확인(404) -> days 검증(400) -> 멱등 실행.
 * next는 days가 없으므로 방장(403) -> 데모 방(404) -> 멱등 실행이고, 다음 시각 계산은 멱등 콜백 안에서
 * 방 행을 잠근 뒤 읽은 now로 한다(다른 이동과 겹쳐도 같은 시각을 읽고 계산하지 않게).
 * 멱등 콜백 안에서는 DB 변경만 한다(시각 이동, 정기 점검 실행 생성). 이유: IdempotencyService는 콜백과 응답 저장을 한
 * 트랜잭션으로 묶어 롤백하는데, 고충 배치는 AI 호출이 있어 되돌릴 수 없고 오래 걸린다.
 * 그래서 고충 배치는 콜백 밖에서, 처음 실행했을 때만 정거장 순서대로 돌린다. 같은 키 재요청은 저장된 응답만 돌려주고
 * 이중 이동도, 추가 실행도 없다. 고충 배치는 다시 불려도 결과가 같은 단계들이지만, 한계가 있다: 프로세스가 콜백 커밋 뒤에 죽으면
 * 그 정거장의 고충 분류(처리 시각 직후 10분 창)는 건너뛰고, 실행 시작·승인 처리 같은 나머지만 정기 배치가 이어받는다.
 */
package com.teamplemate.agentrun.service;

import com.teamplemate.agentrun.dto.DemoAdvance;
import com.teamplemate.agentrun.dto.DemoNextResult;
import com.teamplemate.agentrun.dto.DemoResult;
import com.teamplemate.complaint.port.RoomSettingsPort;
import com.teamplemate.complaint.service.ComplaintBatchService;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.idempotency.IdempotencyService;
import com.teamplemate.shared.idempotency.IdempotentResponse;
import com.teamplemate.shared.port.CurrentMemberPort;
import com.teamplemate.shared.port.DemoClockPort;
import com.teamplemate.shared.port.RoomClockPort;
import com.teamplemate.vote.service.VoteCloser;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

@Service
public class DemoAdvanceService {

    private static final Logger log = LoggerFactory.getLogger(DemoAdvanceService.class);

    private static final int MIN_DAYS = 1;
    private static final int MAX_DAYS = 7;

    private final CurrentMemberPort currentMember;
    private final DemoClockPort demoClock;
    private final RoomClockPort clock;
    private final RoomSettingsPort settings;
    private final AgentRunService runs;
    private final ComplaintBatchService batch;
    private final VoteCloser voteCloser;
    private final IdempotencyService idempotency;
    private final DemoNextCandidates candidates;
    private final DemoNextEventPolicy nextPolicy;

    public DemoAdvanceService(CurrentMemberPort currentMember, DemoClockPort demoClock, RoomClockPort clock,
            RoomSettingsPort settings, AgentRunService runs, ComplaintBatchService batch,
            IdempotencyService idempotency, VoteCloser voteCloser, DemoNextCandidates candidates,
            DemoNextEventPolicy nextPolicy) {
        this.currentMember = currentMember;
        this.demoClock = demoClock;
        this.clock = clock;
        this.settings = settings;
        this.runs = runs;
        this.batch = batch;
        this.idempotency = idempotency;
        this.voteCloser = voteCloser;
        this.candidates = candidates;
        this.nextPolicy = nextPolicy;
    }

    /**
     * @param roomIdValue URL의 방 ID 문자열
     * @param body        요청 본문 원본(없으면 null). days 형식 검사를 방장·데모 방 확인 뒤에 하려고 원본으로 받는다
     * @param key         Idempotency-Key
     * @throws ApiException FORBIDDEN(방장 아님), RESOURCE_NOT_FOUND(일반 방), VALIDATION_ERROR(days),
     *                      IDEMPOTENCY_KEY_REUSED(같은 키 다른 본문)
     */
    public IdempotentResponse<DemoResult> advance(String roomIdValue, JsonNode body, String key) {
        long roomId = roomId(roomIdValue);
        long memberId = requireOwner(roomId);
        if (!demoClock.isDemo(roomId)) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        }
        int days = days(body);

        AtomicReference<List<Instant>> executed = new AtomicReference<>();
        IdempotentResponse<DemoResult> response = idempotency.execute(
                idempotency.scope("member:" + memberId, "POST", "/api/v1/rooms/" + roomId + "/demo/advance"),
                key, new DemoAdvance(days), DemoResult.class, () -> {
                    requireOwner(roomId);
                    // 시각을 읽기 전에 방 행을 잠가, 다른 키의 동시 이동과 겹쳐도 갱신이 사라지지 않게 한다
                    demoClock.lock(roomId);
                    Instant from = clock.roomNow(roomId);
                    Instant to = from.plus(days, ChronoUnit.DAYS);
                    // 시간 이동에서는 고충 처리 시각(정거장)마다 정기 점검과 고충 배치를 돌린다
                    Moved moved = moveAndStart(roomId, from, to, List.of());
                    executed.set(moved.times());
                    return new IdempotentResponse<>(200,
                            new DemoResult(to.atOffset(ZoneOffset.UTC), moved.runIds().size() + moved.times().size(),
                                    moved.runIds()));
                });
        // 처음 실행했을 때만 고충 배치·투표 마감을 돌린다(재요청이면 executed가 비어 있다)
        runAfterMove(roomId, executed.get());
        return response;
    }

    /**
     * 다음 예정 시각까지 이동한다(이슈 #149). 방 시각 이후 가장 이른 후보를 정각으로 올린 시각이 목표다.
     * 후보가 없으면 이동하지 않고 실행도 0이다(eventKind=null).
     *
     * @param roomIdValue URL의 방 ID 문자열
     * @param key         Idempotency-Key
     * @throws ApiException FORBIDDEN(방장 아님), RESOURCE_NOT_FOUND(데모 불가), IDEMPOTENCY_KEY_REUSED
     */
    public IdempotentResponse<DemoNextResult> next(String roomIdValue, String key) {
        long roomId = roomId(roomIdValue);
        long memberId = requireOwner(roomId);
        if (!demoClock.isDemo(roomId)) {
            throw new ApiException(ErrorCode.RESOURCE_NOT_FOUND);
        }

        AtomicReference<List<Instant>> executed = new AtomicReference<>();
        IdempotentResponse<DemoNextResult> response = idempotency.execute(
                idempotency.scope("member:" + memberId, "POST", "/api/v1/rooms/" + roomId + "/demo/next"),
                key, Map.of(), DemoNextResult.class, () -> {
                    requireOwner(roomId);
                    demoClock.lock(roomId);
                    // 잠근 뒤에 now를 읽고 후보를 계산해야, 동시 이동이 끝난 시각 기준으로 다음 상황을 고른다
                    Instant from = clock.roomNow(roomId);
                    var next = nextPolicy.next(from, candidates.collect(roomId, from));
                    if (next.isEmpty()) {
                        executed.set(List.of());
                        return new IdempotentResponse<>(200,
                                new DemoNextResult(from.atOffset(ZoneOffset.UTC), 0, List.of(), null));
                    }
                    Instant to = next.get().target();
                    // 목표 정각에도 정기 점검과 고충 배치를 돌려 에이전트가 새 상황에 반응하게 한다
                    Moved moved = moveAndStart(roomId, from, to, List.of(to));
                    executed.set(moved.times());
                    return new IdempotentResponse<>(200,
                            new DemoNextResult(to.atOffset(ZoneOffset.UTC),
                                    moved.runIds().size() + moved.times().size(), moved.runIds(),
                                    next.get().kind().name()));
                });
        runAfterMove(roomId, executed.get());
        return response;
    }

    /**
     * 이동 본문(멱등 콜백 안): 정거장을 계산하고 시각을 옮기고 정기 점검 실행을 만든다. DB 변경만 한다.
     *
     * @param extraTimes 정거장 외에 추가로 실행할 시각(next의 목표 정각). 정거장과 겹치면 한 번만 쓴다
     * @return 실행 ID와 (정거장 + 추가 시각, 오름차순·중복 없음)
     */
    private Moved moveAndStart(long roomId, Instant from, Instant to, List<Instant> extraTimes) {
        ZoneId zone = clock.roomZone(roomId);
        List<Instant> times = new ArrayList<>(
                DemoStops.between(from, to, settings.complaintBatchTime(roomId), zone));
        for (Instant extra : extraTimes) {
            if (!times.contains(extra)) {
                times.add(extra);
            }
        }
        times.sort(Comparator.naturalOrder());
        demoClock.moveTo(roomId, to);
        // 키는 HourlyRunScheduler와 같은 규칙(정각 Instant.toString())이라 정시 스케줄러와 중복 생성되지 않는다
        List<String> runIds = new ArrayList<>();
        for (Instant time : times) {
            runIds.add(Long.toString(runs.start(roomId, TriggerType.HOURLY,
                    time.truncatedTo(ChronoUnit.HOURS).toString())));
        }
        return new Moved(runIds, times);
    }

    /**
     * 이동 후 처리(콜백 밖): 처음 실행했을 때만(times가 null이 아닐 때) 시각마다 고충 배치, 그다음 투표 마감을 돌린다.
     */
    private void runAfterMove(long roomId, List<Instant> times) {
        if (times == null) {
            return;
        }
        for (Instant time : times) {
            try {
                batch.process(roomId, time);
            } catch (RuntimeException e) {
                // 한 정거장의 실패가 시각 이동과 다른 정거장을 막지 않는다. 메시지에 민감한 글이 섞일 수 있어 클래스만 남긴다
                log.warn("데모 이동 고충 배치 실패: roomId={}, 예외={}", roomId, e.getClass().getName());
            }
        }
        // 옮긴 시각으로 마감이 지난 투표를 닫고 적용한다. 고충 배치 뒤라 그때 게시한 투표는 아직 열려 있다
        try {
            voteCloser.process(roomId);
        } catch (RuntimeException e) {
            log.warn("데모 이동 투표 마감 실패: roomId={}, 예외={}", roomId, e.getClass().getName());
        }
    }

    /** 이동 본문의 결과. runIds는 만든 정기 점검 실행, times는 정기 점검·고충 배치를 돌릴 시각들이다. */
    private record Moved(List<String> runIds, List<Instant> times) {
    }

    private long requireOwner(long roomId) {
        var member = currentMember.require(roomId);
        if (!member.owner()) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
        return member.memberId();
    }

    // 본문은 {"days": 1~7 정수} 하나뿐이다. 문자열·소수·추가 필드·빈 본문은 모두 거절한다
    private static int days(JsonNode body) {
        if (body == null || !body.isObject() || body.size() != 1 || !body.has("days")) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        JsonNode days = body.get("days");
        if (!days.isIntegralNumber() || !days.canConvertToInt()
                || days.intValue() < MIN_DAYS || days.intValue() > MAX_DAYS) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        return days.intValue();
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
