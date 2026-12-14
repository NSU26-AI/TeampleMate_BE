/*
 * 메시지 판단 기록 응답(openapi Trace, API 명세 A078, PRD F-14).
 *
 * 누가 만드나: TraceQueryService. 누가 받나: 모바일 PWA(MessageController가 그대로 돌려준다).
 * 실행 ID, 체크포인트 ID, trigger_key, 도구 입출력 원문은 담지 않는다(고충 출처가 새지 않게).
 */
package com.teamplemate.agentrun.dto;

import java.util.List;

/**
 * @param trigger     에이전트가 깨어난 이유(TriggerType 이름)
 * @param steps       호출 순번대로 정렬한 도구 호출
 * @param finalAction 마지막으로 성공한 쓰기의 이유. 없으면 "추가 행동 없음"
 * @param review      이 실행이 쓴 초안의 최신 검토 결과. 없거나, 팀 기록에서 고충에서 나온 제안이면 null
 */
public record TraceResponse(String trigger, List<Step> steps, String finalAction, ReviewSummary review) {

    /**
     * 도구 호출 한 건.
     *
     * @param sequence      실행 안의 호출 순번(1부터)
     * @param tool          도구 이름
     * @param reasonSummary 이 도구를 고른 짧은 이유
     * @param resultSummary "성공" 또는 "거절: 코드"
     */
    public record Step(int sequence, String tool, String reasonSummary, String resultSummary) {
    }
}
