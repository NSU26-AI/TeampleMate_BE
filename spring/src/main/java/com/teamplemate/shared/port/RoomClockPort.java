/*
 * 방 기준의 "지금"과 시간대를 묻는 포트. 방과 데모 시각(F-17, A089)은 A 도메인 소유다.
 *
 * 누가 부르나: B 도메인의 service(팔로업 하루 1회, 마감 위험도, 승인 대기 24시간 판정 등).
 * 무엇을 부르나: 구현은 room/port의 RoomClockAdapter다. rooms의 timezone과 데모 시각을 읽는다.
 */
package com.teamplemate.shared.port;

import java.time.Instant;
import java.time.ZoneId;

/** 방의 현재 시각과 timezone 조회. 시연에서 시간을 옮길 수 있으므로 서버 시각을 직접 쓰지 않는다. */
public interface RoomClockPort {

    /**
     * @param roomId 방 ID
     * @return 이 방 기준의 현재 시각(데모 시간 이동이 반영된 값)
     */
    Instant roomNow(long roomId);

    /**
     * @param roomId 방 ID
     * @return 방의 timezone. "하루", "현지 시각" 계산의 기준이다
     */
    ZoneId roomZone(long roomId);
}
