package com.teamplemate.timetable.dto;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

@JsonDeserialize(using = FileInput.Reader.class)
public record FileInput(String fileId) {
    public static final class Reader extends ValueDeserializer<FileInput> {
        @Override public FileInput deserialize(JsonParser p, DeserializationContext context) {
            if (!p.hasToken(JsonToken.START_OBJECT) || p.nextToken() != JsonToken.PROPERTY_NAME
                    || !"fileId".equals(p.currentName()) || p.nextToken() != JsonToken.VALUE_STRING) {
                return context.reportInputMismatch(FileInput.class, "fileId 문자열 한 개가 필요합니다.");
            }
            String id = p.getString();
            if (p.nextToken() != JsonToken.END_OBJECT) {
                return context.reportInputMismatch(FileInput.class, "정의되지 않거나 중복된 필드입니다.");
            }
            return new FileInput(id);
        }
    }
}
