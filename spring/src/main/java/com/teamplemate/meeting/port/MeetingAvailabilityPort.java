package com.teamplemate.meeting.port;

import com.teamplemate.meeting.service.MeetingSlotCalculator.Busy;
import java.time.Instant;
import java.util.List;
import java.util.Set;

/** 회의 참석 예정자의 확정 시간표와 개인 일정에서 바쁜 시간을 읽는다. */
public interface MeetingAvailabilityPort {
    List<Busy> busy(long roomId, Set<Long> memberIds, Instant from, Instant to);
}
