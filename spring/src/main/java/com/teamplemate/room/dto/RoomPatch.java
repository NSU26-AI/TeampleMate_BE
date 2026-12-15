package com.teamplemate.room.dto;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.Set;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

public record RoomPatch(int version, String name, Instant deadlineAt, LocalTime complaintBatchTime) {
    private static final Set<String> FIELDS = Set.of("version", "name", "deadlineAt", "complaintBatchTime");
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    public static RoomPatch parse(String raw) {
        JsonNode body;
        try { body = JSON.readTree(raw); }
        catch (JacksonException ex) { throw invalid(); }
        if (body == null || !body.isObject()) throw invalid();
        for (String field : body.propertyNames()) {
            if (!FIELDS.contains(field) || body.get(field).isNull()) throw invalid();
        }
        JsonNode version = body.get("version");
        if (version == null || !version.isIntegralNumber() || !version.canConvertToInt()
                || version.intValue() < 1) throw invalid();
        String name = null;
        Instant deadline = null;
        LocalTime batchTime = null;
        if (body.has("name")) {
            JsonNode value = body.get("name");
            if (!value.isString()) throw invalid();
            name = value.asString();
            if (name.isBlank() || name.codePointCount(0, name.length()) > 100
                    || name.codePoints().anyMatch(Character::isISOControl)) throw invalid();
        }
        if (body.has("deadlineAt")) {
            JsonNode value = body.get("deadlineAt");
            if (!value.isString()) throw invalid();
            try { deadline = OffsetDateTime.parse(value.asString()).toInstant(); }
            catch (DateTimeException ex) { throw invalid(); }
        }
        if (body.has("complaintBatchTime")) {
            JsonNode value = body.get("complaintBatchTime");
            if (!value.isString() || !value.asString().matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]")) throw invalid();
            batchTime = LocalTime.parse(value.asString());
        }
        return new RoomPatch(version.intValue(), name, deadline, batchTime);
    }
    private static ApiException invalid() { return new ApiException(ErrorCode.VALIDATION_ERROR); }
}
