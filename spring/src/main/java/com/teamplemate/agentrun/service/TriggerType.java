/*
 * 에이전트 실행을 시작시키는 트리거의 종류(PRD 트리거 7종, ERD agent_runs.trigger_kind).
 *
 * 누가 쓰나: agentrun 도메인이 실행을 만들 때 기록하고, 도구별 호출 허용 여부를 판단하는 정책
 *            (예: complaint 의 RuleProposalPolicy)이 현재 실행의 트리거를 검사할 때 쓴다.
 * 주의: 상수 이름이 DB 에 문자열로 저장되는 값이므로, 이름을 바꾸면 ERD 와 어긋난다.
 */
package com.teamplemate.agentrun.service;

/** 에이전트 실행의 트리거 종류. */
public enum TriggerType {
    /** 정기 점검. */
    HOURLY,
    /** 팀원의 답장 처리. */
    REPLY,
    /** 회의록 준비 완료. */
    MINUTES_READY,
    /** 투표 종료. */
    VOTE_CLOSED,
    /** 담당 제안 거절. */
    ASSIGNMENT_REJECTED,
    /** 모아 둔 고충의 일괄 처리(접수 즉시가 아니라 정해진 시각에 실행한다). */
    COMPLAINT_BATCH,
    /** 제출 전 점검. */
    PRE_SUBMISSION
}
