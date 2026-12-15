/*
 * 회의 시간 후보를 읽는 포트. 후보 테이블(meeting_candidates)과 후보 계산(A040)은 A 도메인(소현, #116) 소유다.
 *
 * 누가 부르나: meeting 도메인의 MeetingTimeVoteService(A041, 투표를 열기 전 후보 재검증).
 * 무엇을 부르나: 인터페이스만 있다. 구현은 A가 #116에서 만든다. 그 전까지는 UnavailableMeetingCandidateAdapter(503)다.
 */
package com.teamplemate.meeting.port;

import java.time.Instant;
import java.util.List;

public interface MeetingCandidatePort {

    /**
     * 요청한 후보 중 "이 방의 이 회의에 속한" 후보만 돌려준다. 다른 방·다른 회의의 후보와 없는 ID는 결과에서 빠진다
     * (호출자가 요청 개수와 비교해 404로 바꾼다). 만료된 후보도 그대로 돌려주고, 만료 판정은 호출자가 한다.
     *
     * @param roomId       URL의 방 ID
     * @param meetingId    URL의 회의 ID
     * @param candidateIds 요청한 후보 ID(중복 없음, 1~3개)
     * @return 찾은 후보. 순서는 보장하지 않는다
     */
    List<Candidate> find(long roomId, long meetingId, List<Long> candidateIds);

    /**
     * 후보 하나(openapi Candidate에서 투표에 필요한 값).
     *
     * @param relaxation   NONE, LATE_JOIN, SHORTEN
     * @param lateMemberId 늦게 합류하는 팀원(없으면 null)
     * @param expiresAt    이 시각부터는 투표에 쓸 수 없다
     */
    record Candidate(long id, Instant startsAt, Instant endsAt, String relaxation, Long lateMemberId,
            Instant expiresAt) {
    }
}
