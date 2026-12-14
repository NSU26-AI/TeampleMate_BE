/*
 * 활성 방 목록 포트(A 소유). 정기 점검(HOURLY)이 어느 방을 점검할지 알려 준다.
 * 구현은 room/port의 ActiveRoomAdapter다. rooms에서 닫히지 않은(CLOSED가 아닌) 방을 읽는다.
 */
package com.teamplemate.shared.port;

import java.util.List;

public interface ActiveRoomPort {

    /** 점검 대상 방 ID 목록. 없으면 빈 목록. */
    List<Long> activeRoomIds();
}
