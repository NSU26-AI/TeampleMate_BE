/*
 * 임시 어댑터: 후보 저장(A040, 소현 #116)이 main에 오면 진짜 MeetingCandidatePort 구현 빈이 이 빈을 물러나게 한다
 * (MeetingPortConfig의 @ConditionalOnMissingBean). 그 PR에서 이 클래스는 삭제한다.
 * 후보가 없으면 시간 투표를 열 수 없으므로 조용히 성공시키지 않고 503으로 알린다.
 */
package com.teamplemate.meeting.port;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.util.List;

public class UnavailableMeetingCandidateAdapter implements MeetingCandidatePort {

    @Override
    public List<Candidate> find(long roomId, long meetingId, List<Long> candidateIds) {
        throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
    }
}
