/*
 * 마일스톤의 마감 날짜를 묻는 포트. 과제와 계획(마일스톤)은 A 도메인 소유다.
 *
 * 누가 부르나: B의 마감 위험도 조회(A091, TaskRiskPolicy에 넘길 값).
 * 무엇을 부르나: 인터페이스만 있다. A의 서비스가 오기 전에는 NoMilestoneAdapter가 "없음"으로 답한다.
 */
package com.teamplemate.conversation.port;

import java.time.LocalDate;
import java.util.Optional;

/** 마일스톤 마감 날짜 조회. */
public interface MilestonePort {

    /**
     * @param roomId      방 ID. 다른 방의 마일스톤은 조회되지 않아야 한다
     * @param milestoneId 마일스톤 ID
     * @return 방 timezone 기준의 마감 날짜. 이 방에 그런 마일스톤이 없으면 비어 있다
     */
    Optional<LocalDate> dueOn(long roomId, long milestoneId);
}
