/*
 * 할 일 상태값(ERD tasks.status, F-10). TaskProgressPolicy 가 계산 결과로 돌려주고,
 * task 도메인의 엔티티와 유스케이스가 저장·조회할 때 쓴다.
 */
package com.teamplemate.task.entity;

/**
 * 할 일 상태. 이름이 그대로 DB 문자열과 API 값이 되므로 함부로 바꾸지 않는다.
 *
 * <p>"지연"은 여기에 없다. 마감이 지났는지는 조회할 때마다 계산하는 파생 값이고,
 * 마감이 지났다는 이유로 상태를 덮어쓰지 않는다(ERD 상태 전이).
 */
public enum TaskStatus {
    /** 체크한 단계가 하나도 없음. */
    TODO,
    /** 단계 일부만 체크함. */
    IN_PROGRESS,
    /** 모든 단계를 체크함. */
    DONE,
    /** 취소됨. 체크리스트 단계 수로는 만들어지지 않는다. */
    CANCELLED
}
