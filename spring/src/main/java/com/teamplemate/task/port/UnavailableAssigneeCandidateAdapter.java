/*
 * 임시 어댑터: A 구현이 오면 지운다.
 * 담당 후보의 스킬과 가용 시간은 A 도메인(사용자, 방, 시간표)에서 와야 한다. 아직 없으므로 503으로 알린다.
 * 빈 목록을 돌려주지 않는 이유: "후보가 아무도 없다"로 읽혀 잘못된 배분 결과가 나올 수 있다.
 */
package com.teamplemate.task.port;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.time.Instant;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class UnavailableAssigneeCandidateAdapter implements AssigneeCandidatePort {

    @Override
    public List<AssigneeProfile> findActiveProfiles(long roomId, Instant until) {
        throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
    }
}
