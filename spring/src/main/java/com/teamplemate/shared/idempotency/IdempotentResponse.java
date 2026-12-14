package com.teamplemate.shared.idempotency;

/** 저장하고 재전송할 성공 응답. 204는 body를 null로 전달한다. */
public record IdempotentResponse<T>(int status, T body) {
    public IdempotentResponse {
        if (status < 200 || status > 299 || (status == 204 && body != null)) {
            throw new IllegalArgumentException("멱등 처리에는 유효한 성공 응답이 필요합니다.");
        }
    }
}
