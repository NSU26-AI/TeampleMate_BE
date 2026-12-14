/*
 * 판단 기록(A078)에 넣을 검토 결과를 묻는 창구. agentrun이 정의하고 complaint가 구현한다.
 * agentrun이 complaint를 직접 알지 않게 하려고 인터페이스를 쓴다(의존 방향 뒤집기).
 *
 * 누가 부르나: TraceQueryService. 누가 구현하나: complaint 도메인의 ReviewSummaryService.
 */
package com.teamplemate.agentrun.service;

import com.teamplemate.agentrun.dto.ReviewSummary;
import java.util.Optional;

public interface ReviewSummaryPort {

    /**
     * 이 실행이 쓴 초안의 가장 최근 검토 결과.
     *
     * @param runId    초안을 쓴 실행
     * @param teamView 팀이 보는 기록이면 true. 그러면 데이터 패턴 제안만 돌려준다. 고충에서 나온 제안의
     *                 검토 결과가 보이면 고충이 접수됐다는 사실이 드러난다
     */
    Optional<ReviewSummary> latestForRun(long runId, boolean teamView);
}
