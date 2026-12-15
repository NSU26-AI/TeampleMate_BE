/*
 * 임시 어댑터: jobs를 쓰는 진짜 MeetingJobPort가 오면 MeetingJobConfig가 이 빈을 물러나게 한다.
 * jobs 테이블이 아직 main에 없으므로(팀원 PR #78), 호출하면 503으로 알린다.
 * 작업 없이 정리를 시작하면 진행 상황을 알릴 길이 없어, 조용히 성공시키지 않고 시작 자체를 거절한다.
 */
package com.teamplemate.meeting.port;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;

public class UnavailableMeetingJobAdapter implements MeetingJobPort {

    @Override
    public long create(long ownerUserId, long roomId, long meetingId) {
        throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    @Override
    public void advance(long jobId, String stage) {
        throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    @Override
    public void succeed(long jobId) {
        throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
    }

    @Override
    public void fail(long jobId, String errorCode) {
        throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
    }
}
