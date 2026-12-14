/*
 * 테스트용 StepSuggestionPort. AI 서버를 부르지 않고 넣어 둔 단계 목록을 돌려준다.
 * 호출 인자와 "호출할 때 DB 트랜잭션이 열려 있었는지"를 기록한다. 실패도 만든다.
 */
package com.teamplemate.task.port;

import java.util.ArrayList;
import java.util.List;
import org.springframework.transaction.support.TransactionSynchronizationManager;

public final class FakeStepSuggestionPort implements StepSuggestionPort {

    /** 제안 호출 한 번의 인자와 그때의 트랜잭션 여부. */
    public record Call(long roomId, String title, String description, boolean inTransaction) {}

    private static final List<String> DEFAULT = List.of("자료 조사", "초안 작성", "검토");

    private final List<Call> calls = new ArrayList<>();
    private List<String> result = DEFAULT;
    private RuntimeException failure;

    /** 다음 호출부터 돌려줄 단계 목록(AI가 준 그대로, 후처리 전)을 정한다. */
    public void answer(List<String> stepTexts) {
        result = stepTexts;
        failure = null;
    }

    /** 다음 호출부터 실패시킨다. */
    public void fail(RuntimeException failure) {
        this.failure = failure;
    }

    @Override
    public List<String> suggest(long roomId, String title, String description) {
        calls.add(new Call(roomId, title, description,
                TransactionSynchronizationManager.isActualTransactionActive()));
        if (failure != null) {
            throw failure;
        }
        return result;
    }

    public List<Call> calls() {
        return calls;
    }

    /** 넣은 값과 호출 기록을 모두 지운다. */
    public void clear() {
        calls.clear();
        result = DEFAULT;
        failure = null;
    }
}
