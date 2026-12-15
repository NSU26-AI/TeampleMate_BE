/*
 * A089 데모 시간 이동 유스케이스(PRD F-17). 데모 방의 가상 시각을 days일 옮기고, 그 사이 트리거를 시간순으로 실행한다.
 *
 * 누가 부르나: DemoAdvanceController.
 * 무엇을 부르나: CurrentMemberPort(방장 확인), DemoClockPort(데모 여부·시각 이동), RoomClockPort·RoomSettingsPort(현재 시각·시간대·배치 시각),
 *              DemoStops(정거장), AgentRunService(정기 점검 실행 생성), ComplaintBatchService(고충 배치), IdempotencyService(멱등), VoteCloser(투표 마감).
 *
 * 순서(검증 순서도 이 순서다): 방장 확인(403) -> 데모 방 확인(404) -> days 검증(400) -> 멱등 실행.
 * 멱등 콜백 안에서는 DB 변경만 한다(시각 이동, 정기 점검 실행 생성). 이유: IdempotencyService는 콜백과 응답 저장을 한
 * 트랜잭션으로 묶어 롤백하는데, 고충 배치는 AI 호출이 있어 되돌릴 수 없고 오래 걸린다.
 * 그래서 고충 배치는 콜백 밖에서, 처음 실행했을 때만 정거장 순서대로 돌린다. 같은 키 재요청은 저장된 응답만 돌려주고
 * 이중 이동도, 추가 실행도 없다. 고충 배치는 다시 불려도 결과가 같은 단계들이지만, 한계가 있다: 프로세스가 콜백 커밋 뒤에 죽으면
 * 그 정거장의 고충 분류(처리 시각 직후 10분 창)는 건너뛰고, 실행 시작·승인 처리 같은 나머지만 정기 배치가 이어받는다.
 */
package com.teamplemate.agentrun.service;

import com.teamplemate.agentrun.dto.DemoAdvance;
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
import java.util.List;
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

    public DemoAdvanceService(CurrentMemberPort currentMember, DemoClockPort demoClock, RoomClockPort clock,
            RoomSettingsPort settings, AgentRunService runs, ComplaintBatchService batch,
            IdempotencyService idempotency, VoteCloser voteCloser) {
        this.currentMember = currentMember;
        this.demoClock = demoClock;
        this.clock = clock;
        this.settings = settings;
        this.runs = runs;
        this.batch = batch;
        this.idempotency = idempotency;
        this.voteCloser = voteCloser;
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
                    ZoneId zone = clock.roomZone(roomId);
                    List<Instant> stops = DemoStops.between(from, to, settings.complaintBatchTime(roomId), zone);
                    demoClock.moveTo(roomId, to);
                    // 키는 HourlyRunScheduler와 같은 규칙(정각 Instant.toString())이라 정시 스케줄러와 중복 생성되지 않는다
                    List<String> runIds = new ArrayList<>();
                    for (Instant stop : stops) {
                        runIds.add(Long.toString(runs.start(roomId, TriggerType.HOURLY,
                                stop.truncatedTo(ChronoUnit.HOURS).toString())));
                    }
                    executed.set(stops);
                    return new IdempotentResponse<>(200,
                            new DemoResult(to.atOffset(ZoneOffset.UTC), runIds.size() + stops.size(), runIds));
                });

        // 처음 실행했을 때만 고충 배치를 돌린다(재요청이면 executed가 비어 있다)
        List<Instant> stops = executed.get();
        if (stops != null) {
            for (Instant stop : stops) {
                try {
                    batch.process(roomId, stop);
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
        return response;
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
