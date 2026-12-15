/*
 * 회의 시간 투표 결과를 회의에 적용한다(F-06). 채택된 선택지의 시작·종료를 회의에 기록할 뿐 확정하지는 않는다.
 * 확정(SCHEDULED)은 방장이 장소와 안건을 보완해 A042로 한다.
 *
 * 누가 부르나: vote 도메인의 VoteApplier. 적용과 투표의 APPLIED 전이가 한 트랜잭션이다.
 * 적용할 수 없으면(회의가 VOTING이 아님 등) ApiException을 던지고, 투표는 CANCELLED가 된다.
 */
package com.teamplemate.meeting.service;

import com.teamplemate.meeting.entity.Meeting;
import com.teamplemate.meeting.repository.MeetingRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.vote.entity.VoteKind;
import com.teamplemate.vote.service.VoteOutcome;
import com.teamplemate.vote.service.VoteResultHandler;
import java.time.Instant;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class MeetingTimeResultHandler implements VoteResultHandler {

    private final MeetingRepository meetings;

    public MeetingTimeResultHandler(MeetingRepository meetings) {
        this.meetings = meetings;
    }

    @Override
    public VoteKind kind() {
        return VoteKind.MEETING_TIME;
    }

    @Override
    @Transactional
    public void apply(VoteOutcome outcome) {
        if (outcome.meetingId() == null || !MeetingTimeVoteService.SELECT_SLOT.equals(outcome.action())) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
        Meeting meeting = meetings.findForUpdate(outcome.meetingId(), outcome.roomId())
                .orElseThrow(() -> new ApiException(ErrorCode.RESOURCE_NOT_FOUND));
        Map<String, Object> parameters = outcome.parameters();
        // 상태가 VOTING이 아니면(투표 중에 취소됨 등) adoptSlot이 INVALID_STATE를 던진다
        meeting.adoptSlot(Instant.parse((String) parameters.get("startsAt")),
                Instant.parse((String) parameters.get("endsAt")));
    }
}
