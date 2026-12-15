/*
 * 투표 결과를 도메인에 적용하는 처리기(분담안 2절 "투표 결과→도메인 반영"). 적용할 도메인이 구현한다.
 *
 * 누가 부르나: VoteApplier. 적용과 APPLIED 전이가 한 트랜잭션이다.
 * 적용할 수 없는 상황(할 일 완료, 대상 팀원 퇴장 등)이면 ApiException의
 * VALIDATION_ERROR, INVALID_STATE, RESOURCE_NOT_FOUND를 던진다. 그러면 투표는 CANCELLED가 된다.
 */
package com.teamplemate.vote.service;

import com.teamplemate.vote.entity.VoteKind;

public interface VoteResultHandler {

    VoteKind kind();

    void apply(VoteOutcome outcome);
}
