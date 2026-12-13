/*
 * 오류 응답 본문. openapi.json의 Error 스키마와 같은 네 필드만 가진다(additionalProperties=false).
 * BApiExceptionHandler만 만든다.
 */
package com.teamplemate.shared.error;

import java.util.List;

/**
 * @param code        ErrorCode 이름
 * @param message     사용자에게 보여 줄 문장
 * @param requestId   서버 로그를 찾을 때 쓰는 요청 ID. X-Request-Id 헤더와 같다
 * @param fieldErrors 입력 검증에 실패한 항목. 없으면 빈 배열(null이 아니다)
 */
public record ErrorResponse(String code, String message, String requestId, List<FieldViolation> fieldErrors) {

    /**
     * @param field  클라이언트가 보낸 항목 이름
     * @param reason 거절한 이유. 없으면(null) 고정 문구로 바꾼다
     */
    public record FieldViolation(String field, String reason) {

        // openapi.json에서 reason은 string이다. 검증기가 이유 문장을 주지 않아도 null을 내보내지 않는다
        public FieldViolation {
            if (reason == null) {
                reason = "올바르지 않은 값입니다.";
            }
        }
    }
}
