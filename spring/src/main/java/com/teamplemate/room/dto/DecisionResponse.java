/*
 * 보류 결정 한 건(openapi Decision). A090 get_room_status의 pendingDecisions 항목이다.
 * ID는 문자열 BIGINT다(API 명세 1절).
 */
package com.teamplemate.room.dto;

import java.util.List;

public record DecisionResponse(String id, String text, String status, List<String> sourceUtteranceIds,
        String conflictsWithId) {
}
