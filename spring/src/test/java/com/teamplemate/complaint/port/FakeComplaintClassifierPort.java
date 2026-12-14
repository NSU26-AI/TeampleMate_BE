/*
 * 테스트용 ComplaintClassifierPort. AI 서버를 부르지 않고 넣어 둔 결과를 돌려준다.
 * 호출 인자와 "호출할 때 DB 트랜잭션이 열려 있었는지"를 기록한다. 고충별로 실패도 만든다.
 */
package com.teamplemate.complaint.port;

import com.teamplemate.complaint.entity.ComplaintCategory;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.transaction.support.TransactionSynchronizationManager;

public final class FakeComplaintClassifierPort implements ComplaintClassifierPort {

    /** 분류 호출 한 번의 인자와 그때의 트랜잭션 여부. */
    public record Call(long roomId, long complaintId, String text, boolean inTransaction) {}

    private static final Classification DEFAULT =
            new Classification(ComplaintCategory.DELAY, "맡은 일이 늦어지고 있다는 고충", false);

    private final Map<Long, Classification> results = new HashMap<>();
    private final Map<Long, RuntimeException> failures = new HashMap<>();
    private final List<Call> calls = new ArrayList<>();

    /** 이 고충의 분류 결과를 정한다. 정하지 않은 고충은 DELAY 결과를 받는다. */
    public void answer(long complaintId, ComplaintCategory category, String summary, boolean serious) {
        results.put(complaintId, new Classification(category, summary, serious));
    }

    /** 이 고충의 분류 호출을 실패시킨다. */
    public void fail(long complaintId, RuntimeException failure) {
        failures.put(complaintId, failure);
    }

    /** 넣어 둔 실패를 모두 없앤다. AI 서버가 복구된 상황이다. */
    public void recover() {
        failures.clear();
    }

    @Override
    public Classification classify(long roomId, long complaintId, String text) {
        calls.add(new Call(roomId, complaintId, text,
                TransactionSynchronizationManager.isActualTransactionActive()));
        RuntimeException failure = failures.get(complaintId);
        if (failure != null) {
            throw failure;
        }
        return results.getOrDefault(complaintId, DEFAULT);
    }

    public List<Call> calls() {
        return calls;
    }

    /** 넣은 값과 호출 기록을 모두 지운다. */
    public void clear() {
        results.clear();
        failures.clear();
        calls.clear();
    }
}
