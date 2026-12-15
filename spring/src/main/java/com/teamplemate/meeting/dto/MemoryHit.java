/*
 * 회의 기억 검색 결과 한 건(openapi MemoryHit). A096 search_memory의 응답 항목이다.
 * sourceId와 meetingId는 문자열로 직렬화한 BIGINT다. 임베딩, 방 ID, 모델 이름은 담지 않는다.
 */
package com.teamplemate.meeting.dto;

/**
 * @param sourceType DECISION(확정된 결정) 또는 UTTERANCE(그 근거 발언)
 * @param version    색인할 때의 회의록 version(1 이상)
 */
public record MemoryHit(String sourceType, String sourceId, String meetingId, String text, int version) {
}
