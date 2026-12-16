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
     * @param demo  데모 방이면 true(rooms.is_demo). 데모 방은 방 단계를 마무리로 올리는 화면이 없어서
     *              시연 때 리포트에 닿을 수 있도록 리포트 생성의 방 단계 확인을 건너뛴다
     */
    record RoomFacts(String name, String phase, ZoneId zone, boolean demo) {

        /** 일반 방(데모 아님)용 생성자. 기존 호출부와 테스트를 그대로 둔다. */
        public RoomFacts(String name, String phase, ZoneId zone) {
            this(name, phase, zone, false);
        }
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
