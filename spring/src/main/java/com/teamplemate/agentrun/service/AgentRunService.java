/*
 * 에이전트 실행(agent_runs)의 시작과 도구 호출 기록(agent_steps)을 맡는 서비스.
 *
 * 실행의 시작 점유(claim)와 종료 처리(finish)도 여기서 한다. claim은 QUEUED를 한 번만 RUNNING으로 바꾸고,
 * finish는 RUNNING만 결과에 맞게 닫아 LIMITED·INTERRUPTED·종료된 실행을 덮어쓰지 않는다.
 * 승인 대기로 멈춘(INTERRUPTED) 실행은 claimResume으로 한 번만 재개하거나, 재개 없이 closeInterrupted로 닫는다.
 *
 * 누가 부르나: 트리거를 만드는 쪽(start, startPrivate), 고충 처리(requireRun, lockRun, interrupt), ToolCallAspect(reserveStep, completeStep, handlesComplaint),
 *              conversation의 메시지 응답 생성(traceableRunIds)과 판단 기록 조회. 실행 워커(claim, claimResume, finish).
 *              고충 배치(findQueued, findUnfinished, startPrivate, closeInterrupted, isInterrupted, isEnded,
 *              endedBefore),
 *              초안 저장(isEnded).
 * 무엇을 부르나: agentrun의 repository, 방 시계(RoomClockPort).
 *
 * 지키는 규칙: 실행 한 번에 도구 8회·쓰기 3회(PRD, CLAUDE.md 7절).
 * serviceToken만으로는 다른 방에 접근할 수 없다(API 명세 6절).
 */
package com.teamplemate.agentrun.service;

import com.teamplemate.agentrun.entity.AgentRun;
import com.teamplemate.agentrun.entity.AgentStep;
import com.teamplemate.agentrun.entity.RunStatus;
import com.teamplemate.agentrun.entity.RunVisibility;
import com.teamplemate.agentrun.repository.AgentRunRepository;
import com.teamplemate.agentrun.repository.AgentStepRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.RoomClockPort;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AgentRunService {

    private static final Logger log = LoggerFactory.getLogger(AgentRunService.class);

    private static final int MAX_TOOL_CALLS = 8;
    private static final int MAX_WRITE_CALLS = 3;

    // 고충 처리 실행의 트리거 키 형식. 괄호 안이 고충 ID다. 검토에 실패해 배치가 다시 만든 실행은
    // 뒤에 -retry-{처리 시각}이 붙는다(이슈 #73). AI 서버는 threadId가 문맥의 고충과 맞지 않으면 요청을 거절하므로
    // 재시도 실행도 처음 실행과 같은 고충 thread를 써야 한다
    private static final Pattern COMPLAINT_KEY = Pattern.compile("complaint-(\\d+)(?:-retry-\\d+)?");

    private final AgentRunRepository runs;
    private final AgentStepRepository steps;
    private final RoomClockPort clock;
    // 실행을 새로 만들었을 때 RunQueued 이벤트를 내는 데 쓴다(커밋 뒤 워커가 받는다)
    private final ApplicationEventPublisher publisher;

    // JPA의 1차 캐시에 있는 객체를 DB 값으로 다시 읽을 때(refresh) 쓴다
    private final EntityManager entityManager;

    // 트리거별 문맥 제공자(conversation, task 등이 구현). 비어 있어도 동작한다
    private final List<TriggerContextProvider> contextProviders;

    public AgentRunService(AgentRunRepository runs, AgentStepRepository steps, RoomClockPort clock,
            EntityManager entityManager, ApplicationEventPublisher publisher,
            List<TriggerContextProvider> contextProviders) {
        this.contextProviders = contextProviders;
        this.publisher = publisher;
        this.entityManager = entityManager;
        this.runs = runs;
        this.steps = steps;
        this.clock = clock;
    }

    /**
     * 트리거에 대한 실행을 만든다. 같은 방·트리거·키의 실행이 있으면 그 ID를 돌려준다.
     * 동시에 처음 만드는 두 호출 중 하나는 DB의 UNIQUE(uq_agent_runs_trigger)에 걸려 예외가 난다(중복 실행은 없다).
     * 여기서 만드는 실행은 항상 TEAM이다. 제보자 소유의 PRIVATE 실행은 startPrivate로 만든다.
     */
    @Transactional
    public long start(long roomId, TriggerType trigger, String triggerKey) {
        return runs.findByRoomIdAndTriggerKindAndTriggerKey(roomId, trigger, triggerKey)
                .map(AgentRun::getId)
                .orElseGet(() -> queue(AgentRun.queue(roomId, trigger, triggerKey, RunVisibility.TEAM, null)));
    }

    /**
     * 한 팀원 소유의 비공개(PRIVATE) 실행을 만든다(고충 처리). 같은 방·트리거·키의 실행이 있으면 그 ID를 돌려준다.
     * 키가 같으면 소유자를 다시 비교하지 않으므로, 부르는 쪽은 고충 ID처럼 소유자가 정해지는 키를 써야 한다.
     * 동시 호출의 처리는 start와 같다.
     */
    @Transactional
    public long startPrivate(long roomId, TriggerType trigger, String triggerKey, long memberId) {
        return runs.findByRoomIdAndTriggerKindAndTriggerKey(roomId, trigger, triggerKey)
                .map(AgentRun::getId)
                .orElseGet(() -> queue(
                        AgentRun.queue(roomId, trigger, triggerKey, RunVisibility.PRIVATE, memberId)));
    }

    /**
     * 같은 방·트리거·키의 실행이 아직 시작되지 않은(QUEUED) 채 있으면 그 ID를 돌려준다.
     * 실행기 포화로 시작하지 못한 실행을 만든 쪽이 다시 제출할 때 쓴다. 중복 시작은 claim이 막는다.
     */
    @Transactional(readOnly = true)
    public Optional<Long> findQueued(long roomId, TriggerType trigger, String triggerKey) {
        return runs.findByRoomIdAndTriggerKindAndTriggerKey(roomId, trigger, triggerKey)
                .filter(run -> run.getStatus() == RunStatus.QUEUED)
                .map(AgentRun::getId);
    }

    /** 아직 끝나지 않은 실행. queued가 true면 시작하지 못한(QUEUED) 것, false면 도는 중(RUNNING)이다. */
    public record UnfinishedRun(long id, boolean queued) {
    }

    /**
     * 같은 방·트리거에서 키가 접두사로 시작하고 아직 QUEUED나 RUNNING인 실행을 돌려준다.
     * 고충 배치가 이전 재시도 실행이 남아 있는데 또 만드는 일을 막을 때 쓴다(이슈 #73).
     * 멈춘(INTERRUPTED) 실행과 끝난 실행은 포함하지 않는다.
     */
    @Transactional(readOnly = true)
    public Optional<UnfinishedRun> findUnfinished(long roomId, TriggerType trigger, String keyPrefix) {
        return runs.findFirstByRoomIdAndTriggerKindAndTriggerKeyStartingWithAndStatusInOrderById(
                        roomId, trigger, keyPrefix, List.of(RunStatus.QUEUED, RunStatus.RUNNING))
                .map(run -> new UnfinishedRun(run.getId(), run.getStatus() == RunStatus.QUEUED));
    }

    /**
     * 더 돌지 않는 실행(SUCCEEDED, FAILED, LIMITED)인지. QUEUED, RUNNING, INTERRUPTED(재개될 수 있다)와
     * 없는 실행은 false다. 끝난 실행이 남긴 일은 다른 쪽이 이어받아도 겹치지 않는다(이슈 #73).
     */
    @Transactional(readOnly = true)
    public boolean isEnded(long runId) {
        return runs.findById(runId)
                .map(run -> switch (run.getStatus()) {
                    case SUCCEEDED, FAILED, LIMITED -> true;
                    case QUEUED, RUNNING, INTERRUPTED -> false;
                })
                .orElse(false);
    }

    /**
     * 끝난 실행(SUCCEEDED, FAILED, LIMITED)이고 종료 시각(방 시계)이 time보다 앞인지. 같거나 뒤면 false,
     * 끝나지 않았거나 없는 실행도 false다. 고충 배치가 "지난 처리 시각 전에 끝난 실행"만 다시 시도할 때 쓴다.
     */
    @Transactional(readOnly = true)
    public boolean endedBefore(long runId, Instant time) {
        // 종료 시각은 끝난 실행에만 있다(markSucceeded, markFailed, markLimited, closeInterrupted)
        return runs.findById(runId)
                .map(run -> run.getEndedAt() != null && run.getEndedAt().isBefore(time))
                .orElse(false);
    }

    /** 새 실행을 저장하고, ID가 확정된 뒤 RunQueued를 낸다(기존 실행을 돌려줄 때는 부르지 않는다). */
    private long queue(AgentRun run) {
        long id = runs.save(run).getId();
        publisher.publishEvent(new RunQueued(id));
        return id;
    }

    /**
     * 실행을 시작하려고 점유한다(QUEUED → RUNNING). 같은 실행이 두 번 돌지 않도록 행을 잠그고 상태를 다시 확인한다.
     * 방 ID가 있어야 잠금 조회를 할 수 있어, 먼저 읽어 방 ID를 알아낸 뒤 잠그면서 DB 값을 다시 읽는다.
     *
     * @return 점유에 성공하면 AI에 넘길 값. 없거나 QUEUED가 아니면(이미 다른 쪽이 점유함 등) 빈 값
     */
    @Transactional
    public Optional<RunLaunch> claim(long runId) {
        Optional<AgentRun> found = lockById(runId).filter(run -> run.getStatus() == RunStatus.QUEUED);
        found.ifPresent(AgentRun::markRunning);
        return found.map(this::launchOf);
    }

    /**
     * 승인 응답을 받아 멈춘 실행을 재개하려고 점유한다(INTERRUPTED → RUNNING). 같은 승인으로 두 번 재개해
     * 규칙 투표가 두 번 만들어지지 않도록, claim처럼 행을 잠그고 상태를 다시 확인한다.
     * threadId와 문맥은 claim과 같은 방식으로 만들어 같은 체크포인트에서 이어진다(nowAt은 재개 시점의 방 시각).
     *
     * @return 점유에 성공하면 AI에 넘길 값. 없거나 INTERRUPTED가 아니면 빈 값
     */
    @Transactional
    public Optional<RunLaunch> claimResume(long runId) {
        Optional<AgentRun> found = lockById(runId).filter(run -> run.getStatus() == RunStatus.INTERRUPTED);
        found.ifPresent(AgentRun::markResumed);
        return found.map(this::launchOf);
    }

    /**
     * 실행을 행 잠금으로 읽는다. 방 ID 없이 ID만 알기 때문에 먼저 읽고, 잠그면서 DB 값을 다시 읽는다(refresh).
     * 1차 캐시의 옛 상태 대신 최신 상태가 보여, 경합한 두 번째 호출은 앞 호출이 바꾼 상태를 본다.
     * 잠금은 호출한 쪽의 트랜잭션이 끝날 때 풀린다. 없는 실행이면 빈 값이다.
     */
    private Optional<AgentRun> lockById(long runId) {
        Optional<AgentRun> found = runs.findById(runId);
        found.ifPresent(run -> entityManager.refresh(run, LockModeType.PESSIMISTIC_WRITE));
        return found;
    }

    /** 점유한 실행을 AI 서버에 넘길 값으로 바꾼다(claim과 claimResume 공용). */
    private RunLaunch launchOf(AgentRun run) {
        return new RunLaunch(run.getId(), run.getRoomId(), run.getTriggerKind(), run.getTriggerKey(),
                run.getVisibility(), run.getPrivateMemberId(), threadIdOf(run), contextOf(run));
    }

    /**
     * AI 체크포인트 규칙의 thread_id. 엔티티의 checkpointThreadId(room-…)와 형식이 달라 따로 만든다.
     * TEAM은 room:{방}, PRIVATE은 room:{방}:private:{소유자}다. 고충 처리 실행은 뒤에 :complaint:{고충}을 붙인다:
     * 같은 제보자의 고충 두 건이 한 체크포인트를 쓰면 승인 대기 중인 상태가 섞이기 때문이다(ERD "에이전트·리포트").
     */
    private String threadIdOf(AgentRun run) {
        if (run.getVisibility() != RunVisibility.PRIVATE) {
            return "room:" + run.getRoomId();
        }
        String threadId = "room:" + run.getRoomId() + ":private:" + run.getPrivateMemberId();
        if (run.getTriggerKind() != TriggerType.COMPLAINT_BATCH) {
            return threadId;
        }
        Matcher key = COMPLAINT_KEY.matcher(run.getTriggerKey());
        return key.matches() ? threadId + ":complaint:" + key.group(1) : threadId;
    }

    /**
     * AI 문맥을 만든다: 트리거에 맞는 제공자의 문맥에 서버의 현재 시각(nowAt)을 더한다.
     *
     * nowAt이 필요한 이유: AI 모델은 "지금"을 알 방법이 없는데, 재배분 투표의 closesAt이나 POSTPONE의 newDueAt은
     * 지금보다 뒤여야 한다. 모델이 시각을 지어내 400이 나는 일을 막으려고 방 시계의 값을 항상 넣는다.
     * 제공자가 없는 트리거(HOURLY)와 제공자가 예외를 던져 빈 맵으로 진행한 경우에도 들어간다.
     * 제공자가 nowAt 키를 돌려줘도 이 값이 우선한다(덮어쓴다). 값은 Instant.toString(예 2026-12-14T11:00:00Z)이다.
     */
    private Map<String, String> contextOf(AgentRun run) {
        // 제공자가 불변 맵을 돌려줄 수 있어 복사해서 쓴다
        Map<String, String> context = new HashMap<>(providerContextOf(run));
        context.put("nowAt", clock.roomNow(run.getRoomId()).toString());
        return context;
    }

    /**
     * 트리거에 맞는 제공자로 AI 문맥을 만든다. 제공자가 없으면 빈 맵이다.
     * 제공자는 예외 대신 빈 맵을 돌려주는 것이 계약이지만, 예상 못 한 예외가 나도 claim 전체를 죽이지 않는다:
     * 문맥 없이도 에이전트가 도구로 조회할 수 있기 때문이다. 로그에는 클래스 이름만 남긴다(원문 노출 방지).
     */
    private Map<String, String> providerContextOf(AgentRun run) {
        return contextProviders.stream()
                .filter(provider -> provider.supports(run.getTriggerKind()))
                .findFirst()
                .map(provider -> {
                    try {
                        return provider.contextFor(run.getRoomId(), run.getTriggerKey());
                    } catch (RuntimeException e) {
                        log.warn("트리거 문맥 생성 실패: runId={}, 예외={}", run.getId(), e.getClass().getName());
                        return Map.<String, String>of();
                    }
                })
                .orElse(Map.of());
    }

    /**
     * 실행을 결과에 맞게 닫는다. RUNNING만 바꾸고, 이미 LIMITED·INTERRUPTED·종료된 실행은 그대로 둔다
     * (도구 한도 초과나 승인 대기 상태를 정상 종료 보고가 덮어쓰면 안 된다).
     * INTERRUPTED 결과도 같다: 멈춘 실행은 그대로 두고, 아직 RUNNING이면 중단 호출(A108) 없이 보고한 것이라
     * FAILED로 닫는다(RUNNING에 영구히 남지 않게).
     * 예외로 ERROR는 QUEUED도 FAILED로 닫는다: 스레드풀이 가득 차 시작도 못 한 실행을 남기지 않으려는 것이다.
     * 종료 시각은 방 시계로 적는다.
     *
     * REQUIRES_NEW: 리스너가 AFTER_COMMIT 단계에서 부를 때, 일반 REQUIRED는 이미 끝난 트랜잭션에 합류해
     * 변경이 커밋되지 않는다. 항상 새 트랜잭션으로 커밋한다.
     * 주의: 호출자 트랜잭션과 분리된다. 같은 실행 행을 잠근 채(호출자 트랜잭션이 그 행을 잠근 상태로) 부르면
     * 새 트랜잭션이 그 잠금을 기다려 교착하므로 금지한다.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void finish(long runId, RunOutcome outcome) {
        Optional<AgentRun> found = runs.findById(runId);
        if (found.isEmpty()) {
            return;
        }
        AgentRun run = found.get();
        // reserveStep이 다른 트랜잭션에서 LIMITED로 바꿨을 수 있어, 잠그면서 최신 상태를 읽는다
        entityManager.refresh(run, LockModeType.PESSIMISTIC_WRITE);
        boolean running = run.getStatus() == RunStatus.RUNNING;
        boolean queuedError = run.getStatus() == RunStatus.QUEUED && outcome == RunOutcome.ERROR;
        if (!running && !queuedError) {
            return;
        }
        Instant now = clock.roomNow(run.getRoomId());
        // switch 식: RunOutcome에 값이 추가되면 모든 경우를 다루지 않아 컴파일 오류가 난다
        Runnable close = switch (outcome) {
            case COMPLETED -> () -> run.markSucceeded(now);
            case TOOL_BUDGET_EXCEEDED -> () -> run.markLimited(now);
            // INTERRUPTED가 여기까지 왔다면 실행이 RUNNING이다(정상 중단은 위에서 이미 돌아갔다)
            case TOOL_RESULT_UNKNOWN, ERROR, INTERRUPTED -> () -> run.markFailed(now);
        };
        close.run();
    }

    /**
     * 그 방의 살아 있는(QUEUED, RUNNING) 실행의 문맥을 돌려준다. 내부 도구가 호출 허용 여부를 판단할 때 쓴다.
     *
     * @throws ApiException 없거나, 다른 방이거나, 끝났거나 멈춘 실행이면 INVALID_RUN_CAPABILITY
     */
    @Transactional(readOnly = true)
    public RunContext requireRun(long roomId, long runId) {
        return runs.findById(runId)
                .filter(run -> run.getRoomId() == roomId && run.acceptsToolCalls())
                .map(run -> new RunContext(run.getTriggerKind(), run.getVisibility(), run.getPrivateMemberId(),
                        run.getTriggerKey()))
                .orElseThrow(() -> new ApiException(ErrorCode.INVALID_RUN_CAPABILITY));
    }

    /** 행을 잠그고 읽은 실행. interrupted가 true면 승인 등을 기다리며 멈춘 실행이다. */
    public record LockedRun(RunContext context, boolean interrupted) {
    }

    /**
     * A108 전용. 그 방의 실행 행을 잠그고 읽는다. 살아 있는 실행과 함께 멈춘(INTERRUPTED) 실행도 돌려주며,
     * 멈춘 실행에 무엇을 허용할지는 부르는 쪽이 정한다. 잠그는 이유: 같은 실행의 요청 두 개가 동시에 오면
     * 뒤의 요청이 앞의 요청이 남긴 INTERRUPTED를 읽어야 한다. 그래서 트랜잭션 안에서 가장 먼저 부른다.
     *
     * @throws ApiException 없거나, 다른 방이거나, 끝난 실행이면 INVALID_RUN_CAPABILITY
     */
    @Transactional
    public LockedRun lockRun(long roomId, long runId) {
        return runs.findForUpdate(runId, roomId)
                .filter(run -> run.acceptsToolCalls() || run.getStatus() == RunStatus.INTERRUPTED)
                .map(run -> new LockedRun(new RunContext(run.getTriggerKind(), run.getVisibility(),
                        run.getPrivateMemberId(), run.getTriggerKey()), run.getStatus() == RunStatus.INTERRUPTED))
                .orElseThrow(() -> new ApiException(ErrorCode.INVALID_RUN_CAPABILITY));
    }

    /**
     * 실행을 멈춘다(INTERRUPTED). 멈춘 실행은 도구를 부를 수 없다.
     *
     * @throws ApiException 없거나 QUEUED·RUNNING이 아니면 INVALID_STATE
     */
    @Transactional
    public void interrupt(long runId) {
        // reserveStep의 LIMITED 표시와 겹쳐 서로 덮어쓰지 않도록 행을 잠근다
        AgentRun run = runs.findById(runId).orElseThrow(() -> new ApiException(ErrorCode.INVALID_STATE));
        // 같은 트랜잭션에서 먼저 읽은 객체가 있으면 잠금 조회만으로는 옛 상태가 남는다. 잠그면서 DB 값을 다시 읽는다
        entityManager.refresh(run, LockModeType.PESSIMISTIC_WRITE);
        run.markInterrupted();
    }

    /**
     * 멈춘 실행을 재개하지 않고 끝낸다(INTERRUPTED → SUCCEEDED). 승인 거절·만료처럼 더 돌릴 일이 없을 때 쓴다.
     * 그 밖의 상태나 없는 실행은 아무것도 바꾸지 않는다(이미 재개됐거나 끝난 실행을 덮어쓰지 않는다).
     * 종료 시각은 방 시계로 적는다.
     */
    @Transactional
    public void closeInterrupted(long runId) {
        lockById(runId)
                .filter(run -> run.getStatus() == RunStatus.INTERRUPTED)
                .ifPresent(run -> run.closeInterrupted(clock.roomNow(run.getRoomId())));
    }

    /** 승인 등을 기다리며 멈춘(INTERRUPTED) 실행인지. 없는 실행이면 false. */
    @Transactional(readOnly = true)
    public boolean isInterrupted(long runId) {
        return runs.findById(runId)
                .map(run -> run.getStatus() == RunStatus.INTERRUPTED)
                .orElse(false);
    }

    /**
     * 고충 내용을 다룰 수 있는 실행(비공개 실행 또는 고충 처리 트리거)인지. 이 실행에서는 AI가 쓴 문장을
     * 판단 기록에 남기지 않는다. 없는 실행이면 false.
     */
    @Transactional(readOnly = true)
    public boolean handlesComplaint(long runId) {
        return runs.findById(runId)
                .map(run -> run.getVisibility() == RunVisibility.PRIVATE
                        || run.getTriggerKind() == TriggerType.COMPLAINT_BATCH)
                .orElse(false);
    }

    /**
     * 고충 처리(COMPLAINT_BATCH) 실행인지. 팀 메시지의 판단 기록을 막을 때와, 시작이 거절된 실행을
     * 닫을지 정할 때(RunQueuedListener) 쓴다. 없는 실행이면 false.
     */
    @Transactional(readOnly = true)
    public boolean isComplaintBatch(long runId) {
        return runs.findById(runId)
                .map(run -> run.getTriggerKind() == TriggerType.COMPLAINT_BATCH)
                .orElse(false);
    }

    /**
     * 주어진 실행 중 팀 대화에서 "판단 기록 보기"를 열 수 있는 것의 ID.
     * 비공개 실행과 고충 처리(COMPLAINT_BATCH) 실행은 뺀다. 연결이 보이기만 해도 고충이 접수됐다는
     * 사실이 드러나기 때문이다(openapi Trace).
     */
    @Transactional(readOnly = true)
    public Set<Long> traceableRunIds(Collection<Long> runIds) {
        return runs.findAllById(runIds).stream()
                .filter(run -> run.getVisibility() == RunVisibility.TEAM
                        && run.getTriggerKind() != TriggerType.COMPLAINT_BATCH)
                .map(AgentRun::getId)
                .collect(Collectors.toSet());
    }

    /**
     * 본인의 1:1 대화(A072)에서 "판단 기록 보기"를 열 수 있는 실행의 ID.
     * 이 팀원의 비공개(PRIVATE) 실행은 본인에게만 보이는 목록이므로 열 수 있다.
     * 그 밖의 실행은 팀 목록과 같은 규칙(traceableRunIds)을 따른다. 남의 비공개 실행은 절대 포함하지 않는다.
     */
    @Transactional(readOnly = true)
    public Set<Long> traceableRunIdsForOwner(Collection<Long> runIds, long ownerMemberId) {
        return runs.findAllById(runIds).stream()
                .filter(run -> run.getVisibility() == RunVisibility.PRIVATE
                        ? Objects.equals(run.getPrivateMemberId(), ownerMemberId)
                        : run.getTriggerKind() != TriggerType.COMPLAINT_BATCH)
                .map(AgentRun::getId)
                .collect(Collectors.toSet());
    }

    /** 주어진 실행 중 팀에 공개되는(TEAM) 것의 ID. 도구 권한 확인(requireTeamRun)에 쓴다. */
    @Transactional(readOnly = true)
    public Set<Long> teamRunIds(Collection<Long> runIds) {
        return runs.findAllById(runIds).stream()
                .filter(run -> run.getVisibility() == RunVisibility.TEAM)
                .map(AgentRun::getId)
                .collect(Collectors.toSet());
    }

    /**
     * 팀에 영향을 주는 도구(send_message, save_reply_class, propose_assignee, create_reassign_vote)를 부를 수 있는 실행인지 확인한다.
     * 비공개 실행은 고충 내용을 다루므로, 그 실행이 팀 대화나 할 일을 바꾸면 제보 사실이 새어 나갈 수 있다.
     *
     * @throws ApiException 팀 공개(TEAM) 실행이 아니면 INVALID_RUN_CAPABILITY
     */
    @Transactional(readOnly = true)
    public void requireTeamRun(long runId) {
        if (teamRunIds(Set.of(runId)).isEmpty()) {
            throw new ApiException(ErrorCode.INVALID_RUN_CAPABILITY);
        }
    }

    /**
     * 도구를 실행하기 전에 호출 자리를 예약한다.
     *
     * REQUIRES_NEW: 도구의 트랜잭션과 별개로 커밋한다. 도구가 실패해 롤백돼도 호출 기록은 남는다.
     * noRollbackFor: 한도 초과는 실행을 LIMITED로 바꾼 뒤 예외를 던진다. 그 표시가 롤백되면 안 된다.
     * (이 메서드의 다른 ApiException은 아무것도 바꾸기 전에 던진다.)
     *
     * @return 실행 안의 호출 순번(1부터)
     * @throws ApiException 그 방의 살아 있는 실행이 아니면 INVALID_RUN_CAPABILITY,
     *                      한도를 넘으면 TOOL_BUDGET_EXCEEDED(이 호출은 기록하지 않는다)
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, noRollbackFor = ApiException.class)
    public int reserveStep(long roomId, long runId, String tool, String reason, boolean write) {
        // 실행 행을 잠가, 동시에 온 호출이 같은 개수를 읽고 함께 통과하는 일을 막는다
        AgentRun run = runs.findForUpdate(runId, roomId)
                .filter(AgentRun::acceptsToolCalls)
                .orElseThrow(() -> new ApiException(ErrorCode.INVALID_RUN_CAPABILITY));

        // 거절된 호출도 기록에 남아 있으므로 8회와 쓰기 3회에 함께 센다
        int used = steps.countByRunId(runId);
        if (used >= MAX_TOOL_CALLS || (write && steps.countByRunIdAndWriteTrue(runId) >= MAX_WRITE_CALLS)) {
            run.markLimited(clock.roomNow(roomId));
            throw new ApiException(ErrorCode.TOOL_BUDGET_EXCEEDED);
        }

        int sequence = used + 1;
        steps.save(AgentStep.reserve(runId, sequence, tool, reason, write));
        return sequence;
    }

    /** 예약한 호출에 결과 코드를 적는다. 도구 트랜잭션과 별개로 커밋한다. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void completeStep(long runId, int sequence, String resultCode) {
        steps.findByRunIdAndSequence(runId, sequence)
                .orElseThrow(() -> new IllegalStateException("예약한 도구 호출 기록이 없습니다."))
                .complete(resultCode);
    }
}
