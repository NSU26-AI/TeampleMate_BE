/*
 * 폴백 어댑터: MeetingJobPort 구현이 하나도 없을 때만 MeetingJobConfig가 만든다.
 * 지금은 JobsMeetingJobAdapter(jobs 테이블 사용)가 있어 실제로는 쓰이지 않는다.
 * 혹시 쓰이게 되면 호출 시 503으로 알린다. 작업 없이 정리를 시작하면 진행 상황을 알릴 길이 없어,
 * 조용히 성공시키지 않고 시작 자체를 거절한다.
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
