/*
 * 테스트용 ReviewGatewayPort. AI 서버를 부르지 않고 넣어 둔 판정을 돌려준다.
 * 호출 인자와 "호출할 때 DB 트랜잭션이 열려 있었는지"를 기록한다. 실패와 "검토 중에 벌어지는 일"도 만든다.
 */
package com.teamplemate.complaint.port;

import java.util.ArrayList;
import java.util.List;
import org.springframework.transaction.support.TransactionSynchronizationManager;

public final class FakeReviewGatewayPort implements ReviewGatewayPort {

    /** 검토 호출 한 번의 인자와 그때의 트랜잭션 여부. */
    public record Call(long roomId, long proposalId, int version, String text, List<String> options,
            List<String> memberNames, List<String> evidence, boolean inTransaction) {}

    private final List<Call> calls = new ArrayList<>();

    private Verdict verdict = new Verdict(true, List.of());
    private RuntimeException failure;
    private Runnable duringCall;

    /** 이후 호출은 통과를 돌려준다(기본값). */
    public void pass() {
        verdict = new Verdict(true, List.of());
        failure = null;
    }

    /** 이후 호출은 주어진 사유의 실패를 돌려준다. 계약 밖의 값도 넣을 수 있다. */
    public void reject(String... reasons) {
        verdict = new Verdict(false, List.of(reasons));
        failure = null;
    }

    /** 이후 호출을 예외로 끝낸다. */
    public void fail(RuntimeException exception) {
        failure = exception;
    }

    /** 다음 호출 한 번이 처리되는 동안 실행할 일. 검토 중에 다른 요청이 데이터를 바꾼 상황을 만든다. */
    public void duringCall(Runnable action) {
        duringCall = action;
    }

    @Override
    public Verdict review(long roomId, long proposalId, int version, String text, List<String> options,
            List<String> memberNames, List<String> evidence) {
        boolean inTransaction = TransactionSynchronizationManager.isActualTransactionActive();
        calls.add(new Call(roomId, proposalId, version, text, List.copyOf(options), List.copyOf(memberNames),
                List.copyOf(evidence), inTransaction));
        Runnable action = duringCall;
        duringCall = null;
        // 트랜잭션 안에서 불렸다면 실행하지 않는다. 잠근 행을 다른 연결로 고치면 테스트가 끝나지 않는다
        if (action != null && !inTransaction) {
            action.run();
        }
        if (failure != null) {
            throw failure;
        }
        return verdict;
    }

    public List<Call> calls() {
        return calls;
    }

    /** 넣은 값과 호출 기록을 모두 지운다. */
    public void clear() {
        calls.clear();
        pass();
        duringCall = null;
    }
}
