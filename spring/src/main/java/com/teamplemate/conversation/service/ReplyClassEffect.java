/*
 * 답장 분류마다 다른 후속 처리. 분류별 구현을 빈으로 등록하면 ReplyClassService가 골라 부른다
 * (if/switch를 늘리지 않는다, .claude/rules/spring.md). 구현이 없는 분류(PROGRESS, CANNOT)는 기록만 한다.
 */
package com.teamplemate.conversation.service;

import com.teamplemate.conversation.entity.ReplyClass;

interface ReplyClassEffect {

    /** 이 처리가 맡는 분류. */
    ReplyClass handles();

    /** 분류의 효과를 적용한다. 부르는 쪽 트랜잭션 안에서 돌고, 예외를 던지면 분류 저장까지 되돌아간다. */
    void apply(Context context);

    /**
     * @param memberId          답장한 팀원(질문 대상)
     * @param connectedMemberId 요청에 없으면 null
     * @param runId             분류한 에이전트 실행
     */
    record Context(long roomId, long taskId, long memberId, Long connectedMemberId, long runId) {
    }
}
