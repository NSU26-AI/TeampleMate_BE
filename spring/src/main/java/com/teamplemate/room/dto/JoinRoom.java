package com.teamplemate.room.dto;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

@JsonDeserialize(using = JoinRoom.Reader.class)
public record JoinRoom(String token, String nickname, boolean shareSchedule, boolean acceptContributionNotice) {
    @Override public String toString() { return "JoinRoom[redacted]"; }

    public static final class Reader extends ValueDeserializer<JoinRoom> {
        @Override
        public JoinRoom deserialize(JsonParser parser, DeserializationContext context) {
            if (!parser.hasToken(JsonToken.START_OBJECT)) return invalid(context);
            String token = null;
            String nickname = null;
            boolean share = false;
            boolean notice = false;
            int seen = 0;
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                if (!parser.hasToken(JsonToken.PROPERTY_NAME)) return invalid(context);
                String name = parser.currentName();
                JsonToken value = parser.nextToken();
                int bit = switch (name) {
                    case "token" -> 1;
                    case "nickname" -> 2;
                    case "shareSchedule" -> 4;
                    case "acceptContributionNotice" -> 8;
                    default -> 0;
                };
                if (bit == 0 || (seen & bit) != 0) return invalid(context);
                seen |= bit;
                if (bit == 1 || bit == 2) {
                    if (value != JsonToken.VALUE_STRING) return invalid(context);
                    if (bit == 1) token = parser.getString();
                    else nickname = parser.getString();
                } else {
                    if (value != JsonToken.VALUE_TRUE) return invalid(context);
                    if (bit == 4) share = true;
                    else notice = true;
                }
            }
            if (seen != 15) return invalid(context);
            return new JoinRoom(token, nickname, share, notice);
        }

        @Override public JoinRoom getNullValue(DeserializationContext context) { return invalid(context); }

        private static JoinRoom invalid(DeserializationContext context) {
            return context.reportInputMismatch(JoinRoom.class, "입장 요청 필드를 확인해 주세요.");
        }
    }
}
