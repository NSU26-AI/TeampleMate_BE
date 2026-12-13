/*
 * 임시 어댑터: A의 투표 서비스가 연결되면 지운다.
 * 투표 엔진은 A 도메인 소유다. 아직 없으므로 503으로 알린다. 가짜 투표 ID를 돌려주면
 * 팀 대화에 열리지 않는 투표가 안내되므로 실패가 낫다.
 */
package com.teamplemate.task.port;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.port.OpenedVote;
import java.time.Instant;
import org.springframework.stereotype.Component;

@Component
public class UnavailableReassignVoteAdapter implements ReassignVotePort {

    @Override
    public OpenedVote open(long roomId, long taskId, Instant closesAt, Options options) {
        throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
    }
}
