/*
 * 테스트용 MeetingCandidatePort. meeting_candidates(A 소유, #116) 없이 후보를 메모리에 넣어 두고
 * "이 방의 이 회의에 속한 후보만" 돌려주는 계약을 흉내 낸다.
 */
package com.teamplemate.meeting.port;

import java.util.ArrayList;
import java.util.List;

public final class FakeMeetingCandidatePort implements MeetingCandidatePort {

    private record Stored(long roomId, long meetingId, Candidate candidate) {
    }

    private final List<Stored> stored = new ArrayList<>();

    public synchronized void add(long roomId, long meetingId, Candidate candidate) {
        stored.add(new Stored(roomId, meetingId, candidate));
    }

    @Override
    public synchronized List<Candidate> find(long roomId, long meetingId, List<Long> candidateIds) {
        return stored.stream()
                .filter(s -> s.roomId == roomId && s.meetingId == meetingId && candidateIds.contains(s.candidate.id()))
                .map(Stored::candidate).toList();
    }

    /** 넣은 후보를 모두 지운다. 컨텍스트를 함께 쓰는 테스트가 앞 테스트의 영향을 받지 않게 한다. */
    public synchronized void clear() {
        stored.clear();
    }
}
