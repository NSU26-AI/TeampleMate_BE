package com.teamplemate.room.dto;

import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;

/** RoomInput에만 적용해 다른 도메인의 JSON 해석은 바꾸지 않는다. */
final class RoomJson {
    private RoomJson() { }

    static final class Text extends ValueDeserializer<String> {
        @Override public String deserialize(JsonParser parser, DeserializationContext context) {
            if (parser.hasToken(JsonToken.VALUE_STRING)) return parser.getString();
            return context.reportInputMismatch(String.class, "문자열이어야 합니다.");
        }
    }

    static final class Timezone extends ValueDeserializer<String> {
        @Override public String deserialize(JsonParser parser, DeserializationContext context) {
            if (parser.hasToken(JsonToken.VALUE_STRING)) return parser.getString();
            return context.reportInputMismatch(String.class, "timezone은 문자열이어야 합니다.");
        }
        @Override public String getAbsentValue(DeserializationContext context) { return "Asia/Seoul"; }
        @Override public String getNullValue(DeserializationContext context) {
            return context.reportInputMismatch(String.class, "timezone은 null일 수 없습니다.");
        }
    }

    static final class Consent extends ValueDeserializer<Boolean> {
        @Override public Boolean deserialize(JsonParser parser, DeserializationContext context) {
            if (parser.hasToken(JsonToken.VALUE_TRUE) || parser.hasToken(JsonToken.VALUE_FALSE)) {
                return parser.getBooleanValue();
            }
            return context.reportInputMismatch(Boolean.class, "동의 값은 boolean이어야 합니다.");
        }
    }

    static final class Deadline extends ValueDeserializer<OffsetDateTime> {
        @Override public OffsetDateTime deserialize(JsonParser parser, DeserializationContext context) {
            if (parser.hasToken(JsonToken.VALUE_STRING)) {
                try { return OffsetDateTime.parse(parser.getString()); }
                catch (DateTimeParseException ignored) { }
            }
            return context.reportInputMismatch(OffsetDateTime.class, "offset이 있는 ISO 8601 시각이어야 합니다.");
        }
    }
}
