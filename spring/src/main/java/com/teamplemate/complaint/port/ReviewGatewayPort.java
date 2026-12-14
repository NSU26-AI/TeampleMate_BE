/*
 * 규칙 초안의 독립 검토(F-20)를 AI 검토 에이전트에게 맡기는 포트. 제보자가 티 나지 않는지, 특정인을 겨냥하지
 * 않는지, 근거와 맞는지를 검토 에이전트가 판정한다. 판정의 검증과 저장은 Spring이 한다(API 명세 6절).
 *
 * 누가 부르나: ProposalReviewService. DB 트랜잭션 밖에서 부른다.
 * 무엇을 부르나: 구현은 HttpReviewGatewayAdapter(AI 서버 호출).
 */
package com.teamplemate.complaint.port;

import java.util.List;

/** 규칙 초안 검토. */
public interface ReviewGatewayPort {

    /**
     * @param memberNames 팀원 이름과 닉네임. 특정인 지목을 검사할 때 쓴다
     * @param evidence    서버가 확인한 근거 문장. 고충 원문은 넣지 않는다
     * @return 검토 에이전트의 판정. 사유 값이 계약에 맞는지는 호출자가 검사해야 한다
     * @throws com.teamplemate.shared.error.ApiException 판정을 받지 못하면 DEPENDENCY_UNAVAILABLE
     */
    Verdict review(long roomId, long proposalId, int version, String text, List<String> options,
            List<String> memberNames, List<String> evidence);

    /** 판정 결과. */
    record Verdict(boolean passed, List<String> failureReasons) {}
}
