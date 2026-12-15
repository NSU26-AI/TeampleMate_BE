/*
 * 방 설정 중 complaint가 쓰는 값만 묻는 포트. 방 설정은 A 도메인 소유다.
 *
 * 누가 부르나: NextCheckScheduler(고충을 다시 확인할 시각), RuleVoteService(게시 배치 시각),
 *            ComplaintBatchService(처리 시각).
 * 무엇을 부르나: 구현은 room/port의 RoomSettingsAdapter다. rooms의 설정 값을 읽는다.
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
