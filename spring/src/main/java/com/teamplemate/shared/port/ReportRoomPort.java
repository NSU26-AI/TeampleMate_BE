/*
 * 기여 리포트가 방의 기본 사실(이름, 단계, 시간대)과 팀원 목록, "지금 요청한 사람"을 묻는 포트.
 * 방과 팀원은 A 도메인 소유이므로 report는 이 포트로만 읽는다.
 *
 * 누가 부르나: report 도메인의 서비스.
 * 무엇을 부르나: room의 ReportRoomAdapter가 rooms, room_members를 읽는다.
 */
package com.teamplemate.shared.port;

import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

public interface ReportRoomPort {

    /**
     * @param name  방 이름
     * @param phase 방 단계 문자열(예: IN_PROGRESS, CLOSED)
     * @param zone  방의 timezone
     */
    record RoomFacts(String name, String phase, ZoneId zone) {
    }

    /** @throws com.teamplemate.shared.error.ApiException 방이 없으면 RESOURCE_NOT_FOUND */
    RoomFacts room(long roomId);

    /** @return 이 방의 활성(ACTIVE) 팀원 ID. 탈퇴한 팀원은 제외한다 */
    List<Long> activeMemberIds(long roomId);

    /**
     * @return 로그인 사용자의 이 방 팀원 ID. 탈퇴(LEFT)한 본인도 찾는다. 이 방의 팀원이었던 적이 없으면 빈 값
     * @throws com.teamplemate.shared.error.ApiException 로그인하지 않았으면 UNAUTHENTICATED
     */
    Optional<Long> subjectMemberId(long roomId);
}
