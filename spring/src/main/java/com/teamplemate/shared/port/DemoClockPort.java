/*
 * 데모 방의 가상 시각(rooms.demo_clock_at)을 옮기는 포트(A089, PRD F-17). 방과 데모 시각은 A 도메인 소유다.
 *
 * 누가 부르나: agentrun의 DemoAdvanceService.
 * 무엇을 부르나: 구현은 room/port의 DemoClockAdapter다(분담안: B는 방 서비스에 가상 시각 변경을 요청한다).
 * 시각을 "읽는" 일은 RoomClockPort가 맡고, 이 포트는 데모 여부 확인과 "옮기기"만 한다(인터페이스 분리).
 */
package com.teamplemate.shared.port;

import java.time.Instant;

/** 데모 방 시각 이동. OS 시각은 건드리지 않고 해당 방의 값만 바꾼다. */
public interface DemoClockPort {

    /**
     * @param roomId 방 ID
     * @return 데모 방이면 true, 일반 방이면 false
     * @throws com.teamplemate.shared.error.ApiException RESOURCE_NOT_FOUND: 방이 없을 때
     */
    boolean isDemo(long roomId);

    /**
     * 데모 방의 행을 잠근다(호출자의 트랜잭션이 끝날 때까지). 서로 다른 키의 동시 이동이 같은 시각을 읽고
     * 덮어쓰는 갱신 손실을 막으려고, 시각을 읽기 전에 부른다. 뒤따르는 요청은 앞 요청이 커밋한 값을 읽는다.
     *
     * @throws com.teamplemate.shared.error.ApiException RESOURCE_NOT_FOUND: 데모 방이 아니거나 없을 때
     */
    void lock(long roomId);

    /**
     * 데모 방의 가상 현재 시각을 to로 옮긴다. 일반 방의 행은 바꾸지 않는다.
     *
     * @param roomId 방 ID
     * @param to     옮길 목표 시각
     * @throws com.teamplemate.shared.error.ApiException RESOURCE_NOT_FOUND: 데모 방이 아니거나 없을 때
     */
    void moveTo(long roomId, Instant to);

    /**
     * 모든 일반 방을 데모 방(is_demo=true)으로 바꾼다. 데모 플래그가 켜진 채 서버가 뜰 때 한 번 부르며(이슈 #149),
     * 이미 데모인 방은 건드리지 않는다.
     *
     * @return 새로 데모가 된 방 수
     */
    int markAllDemo();
}
