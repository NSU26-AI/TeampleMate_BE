/*
 * B 요청 DTO의 필드에만 붙이는 엄격한 JSON 해석기(@JsonDeserialize).
 * Jackson 기본 동작은 숫자를 시각으로, "30"이나 1.5를 정수로 바꿔 받는데 openapi 타입과 다르다.
 * 전역 Jackson 설정을 바꾸면 A의 DTO에도 영향이 가므로 필드 단위로만 적용한다.
 * reportInputMismatch가 던지는 예외는 "읽을 수 없는 본문"(400 VALIDATION_ERROR)이 된다.
 */
package com.teamplemate.task.dto;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

final class StrictJson {

    private StrictJson() {
    }

    /** offset이 있는 ISO 8601 문자열만 받는다. */
    static final class IsoDateTime extends ValueDeserializer<OffsetDateTime> {

        @Override
        public OffsetDateTime deserialize(JsonParser parser, DeserializationContext context) {
            if (parser.hasToken(JsonToken.VALUE_STRING)) {
                try {
                    return OffsetDateTime.parse(parser.getString());
                } catch (DateTimeParseException e) {
                    // 아래의 공통 오류로 답한다
                }
            }
            return context.reportInputMismatch(OffsetDateTime.class, "offset이 있는 ISO 8601 문자열이어야 합니다.");
        }
    }

    /** JSON의 true, false만 받는다("true"나 1은 거절). */
    static final class TrueOrFalse extends ValueDeserializer<Boolean> {

        @Override
        public Boolean deserialize(JsonParser parser, DeserializationContext context) {
            if (parser.hasToken(JsonToken.VALUE_TRUE) || parser.hasToken(JsonToken.VALUE_FALSE)) {
                return parser.getBooleanValue();
            }
            return context.reportInputMismatch(Boolean.class, "true 또는 false여야 합니다.");
        }
    }

    /** JSON 정수만 받는다. int 범위를 넘으면 getIntValue가 거절한다. */
    static final class WholeNumber extends ValueDeserializer<Integer> {

        @Override
        public Integer deserialize(JsonParser parser, DeserializationContext context) {
            if (parser.hasToken(JsonToken.VALUE_NUMBER_INT)) {
                return parser.getIntValue();
            }
            return context.reportInputMismatch(Integer.class, "정수여야 합니다.");
        }
    }
}
