/*
 * 기여 리포트 버전의 상태(ERD report_snapshots.status). DB의 CHECK 제약과 값이 같아야 한다.
 * 흐름: AWAITING_CONFIRMATIONS -> READY -> GENERATING -> GENERATED, 재생성되면 이전 버전은 SUPERSEDED.
 */
package com.teamplemate.report.entity;

public enum ReportStatus {
    /** 팀원 확인을 기다리는 중 */
    AWAITING_CONFIRMATIONS,
    /** 전원이 같은 버전을 확인함. PDF를 만들 수 있다 */
    READY,
    /** PDF 생성 중 */
    GENERATING,
    /** PDF 생성 완료 */
    GENERATED,
    /** 새 버전이 만들어져 더 이상 쓰지 않는 버전 */
    SUPERSEDED
}
