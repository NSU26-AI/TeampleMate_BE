/*
 * openapi Consent. 녹음 동의는 true만 보낼 수 있다(동의 철회는 이 API에 없다).
 *
 * 값을 불리언으로 바로 바인딩하면 Jackson이 "true"(문자열)나 1을 true로 너그럽게 바꿔 받는다.
 * 계약은 불리언 true 하나뿐이므로, 컨트롤러가 본문을 JsonNode로 받고 여기서 엄격하게 확인한다.
 */
package com.teamplemate.meeting.dto;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import tools.jackson.databind.JsonNode;

public final class Consent {

    private Consent() {
    }

    /**
     * 본문이 정확히 {"consent": true}(불리언)인지 확인한다.
     *
     * @throws ApiException VALIDATION_ERROR: 객체가 아니거나, 다른 필드가 있거나, consent가 없거나 true 불리언이 아닐 때
     */
    public static void requireTrue(JsonNode body) {
        boolean valid = body != null && body.isObject() && body.size() == 1 && body.has("consent")
                && body.get("consent").isBoolean() && body.get("consent").booleanValue();
        if (!valid) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
    }
}
