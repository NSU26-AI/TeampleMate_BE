/*
 * RunQueued 이벤트를 커밋 뒤에 받아 비동기 워커를 부르는 리스너(이슈 #34).
 * AFTER_COMMIT인 이유: 커밋 전에 AI가 호출되면 아직 보이지 않거나 롤백될 행을 돌리게 된다.
 * 스레드풀이 가득 차면 워커 호출이 TaskRejectedException으로 거절되므로, 그 실행을 ERROR로 닫는다
 * (finish는 QUEUED의 ERROR를 FAILED로 닫는다). 그러지 않으면 실행이 QUEUED로 남아 사라진다.
 * 예외는 고충 처리(COMPLAINT_BATCH) 실행이다. 트리거 키가 고충 ID라 닫으면 다시 만들 수 없으므로 QUEUED로 두고,
 * 고충 배치(ComplaintBatchService)가 다음 주기에 다시 제출한다.
 * AFTER_COMMIT 시점에도 원래 트랜잭션 자원이 스레드에 남아 있어, 일반 @Transactional(REQUIRED)은 이미 끝난
 * 트랜잭션에 합류해 변경이 저장되지 않는다. 그래서 finish는 REQUIRES_NEW로 새 트랜잭션을 연다.
 */
package com.teamplemate.agentrun.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

// auto-start 속성이 false이면 이 리스너를 등록하지 않아 실행이 QUEUED로 남는다(기본은 켜짐).
// 기존 테스트가 start로 만든 QUEUED 실행을 그대로 쓰도록 테스트 설정에서만 끈다. 운영은 항상 켠다
@Component
@ConditionalOnProperty(name = "teamplemate.agent-run.auto-start", havingValue = "true", matchIfMissing = true)
public class RunQueuedListener {

    private static final Logger log = LoggerFactory.getLogger(RunQueuedListener.class);

    private final AgentRunWorker worker;
    private final AgentRunService runs;

    public RunQueuedListener(AgentRunWorker worker, AgentRunService runs) {
        this.worker = worker;
        this.runs = runs;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onRunQueued(RunQueued event) {
        try {
            worker.execute(event.runId());
        } catch (TaskRejectedException e) {
            log.warn("에이전트 실행기가 가득 참: runId={}", event.runId());
            try {
                // 고충 처리 실행은 닫지 않는다(파일 머리 설명). 확인에 실패해도 QUEUED로 남아 배치가 다시 제출한다
                if (!runs.isComplaintBatch(event.runId())) {
                    runs.finish(event.runId(), RunOutcome.ERROR);
                }
            } catch (RuntimeException failure) {
                // 커넥션 고갈 등으로 닫기에 실패해도 start() 호출자(예: 고충 접수)로 예외를 퍼뜨리지 않는다
                log.warn("거절된 실행을 닫지 못함: runId={}, 예외={}", event.runId(),
                        failure.getClass().getSimpleName());
            }
        }
    }
}
