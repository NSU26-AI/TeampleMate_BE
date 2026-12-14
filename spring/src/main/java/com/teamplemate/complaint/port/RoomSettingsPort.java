/*
 * 방 설정 중 complaint가 쓰는 값만 묻는 포트. 방 설정은 A 도메인 소유다.
 *
 * 누가 부르나: PrivateReplyService, RuleProposalService. 고충을 다시 확인할 시각을 정할 때.
 * 무엇을 부르나: 인터페이스만 있다. 실제 구현(Adapter)은 A의 방 서비스가 완성되면 연결한다.
 */
package com.teamplemate.complaint.port;

import java.time.LocalTime;

/** 방 설정 조회. */
public interface RoomSettingsPort {

    /**
     * @param roomId 방 ID
     * @return 모아 둔 고충을 처리하는 방 현지 시각
     */
    LocalTime complaintBatchTime(long roomId);
}
