/*
 * 활성 방 목록 포트(A 소유). 정기 점검(HOURLY)이 어느 방을 점검할지 알려 준다.
 * 구현은 A의 방 서비스가 맡는다. 구현이 오기 전에는 UnavailableActiveRoomAdapter(빈 목록)를 쓴다.
 */
package com.teamplemate.shared.port;

import java.util.List;

public interface ActiveRoomPort {

    /** 점검 대상 방 ID 목록. 없으면 빈 목록. */
    List<Long> activeRoomIds();
}
