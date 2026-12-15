package com.teamplemate.timetable.dto;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

public record TimetableConfirmation(int version, List<ClassEvent> events) {
    private static final Set<String> ROOT_FIELDS = Set.of("version", "events");
    private static final Set<String> EVENT_FIELDS = Set.of("kind", "title", "location", "recurrence",
            "dayOfWeek", "startTime", "endTime", "startsAt", "endsAt", "validFrom", "validUntil", "timezone");
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    public record ClassEvent(String title, String location, String recurrence, Short dayOfWeek,
            LocalTime startTime, LocalTime endTime, Instant startsAt, Instant endsAt,
            LocalDate validFrom, LocalDate validUntil, String timezone) {
        @Override public String toString() { return "ClassEvent[redacted]"; }
    }

    public static JsonNode read(String raw) {
        try {
            return JSON.readTree(raw);
        } catch (JacksonException ex) {
            throw invalid();
        }
    }

    public static TimetableConfirmation parse(JsonNode body) {
        fields(body, ROOT_FIELDS);
        JsonNode version = body.get("version");
        JsonNode events = body.get("events");
        if (version == null || !version.isIntegralNumber() || !version.canConvertToInt() || version.intValue() < 1
                || events == null || !events.isArray()) throw invalid();
        var result = new ArrayList<ClassEvent>();
        for (JsonNode event : events) result.add(event(event));
        return new TimetableConfirmation(version.intValue(), List.copyOf(result));
    }

    private static ClassEvent event(JsonNode node) {
        fields(node, EVENT_FIELDS);
        if (!"CLASS".equals(required(node, "kind"))) throw invalid();
        String title = text(required(node, "title"), 200);
        String location = node.has("location") ? bounded(required(node, "location"), 200) : null;
        String recurrence = required(node, "recurrence");
        String timezone = text(required(node, "timezone"), 50);
        try {
            ZoneId.of(timezone);
            if ("WEEKLY".equals(recurrence)) {
                absent(node, "startsAt", "endsAt");
                JsonNode day = node.get("dayOfWeek");
                if (day == null || !day.isIntegralNumber() || !day.canConvertToInt()
                        || day.intValue() < 1 || day.intValue() > 7) throw invalid();
                LocalTime start = time(required(node, "startTime"));
                LocalTime end = time(required(node, "endTime"));
                LocalDate from = date(required(node, "validFrom"));
                LocalDate until = date(required(node, "validUntil"));
                if (!start.isBefore(end) || from.isAfter(until)) throw invalid();
                return new ClassEvent(title, location, recurrence, (short) day.intValue(), start, end,
                        null, null, from, until, timezone);
            }
            if ("ONCE".equals(recurrence)) {
                absent(node, "dayOfWeek", "startTime", "endTime", "validFrom", "validUntil");
                Instant start = instant(required(node, "startsAt"));
                Instant end = instant(required(node, "endsAt"));
                if (!start.isBefore(end)) throw invalid();
                return new ClassEvent(title, location, recurrence, null, null, null, start, end, null, null, timezone);
            }
            throw invalid();
        } catch (DateTimeException ex) {
            throw invalid();
        }
    }

    private static void fields(JsonNode node, Set<String> allowed) {
        if (node == null || !node.isObject()) throw invalid();
        for (String name : node.propertyNames()) {
            if (!allowed.contains(name) || node.get(name).isNull()) throw invalid();
        }
    }
    private static String required(JsonNode node, String name) {
        JsonNode value = node.get(name);
        if (value == null || !value.isString()) throw invalid();
        return value.asString();
    }
    private static String text(String value, int max) {
        if (value.isBlank()) throw invalid();
        return bounded(value, max);
    }
    private static String bounded(String value, int max) {
        if (value.codePointCount(0, value.length()) > max || value.codePoints().anyMatch(Character::isISOControl)) throw invalid();
        return value;
    }
    private static void absent(JsonNode node, String... names) {
        for (String name : names) if (node.has(name)) throw new ApiException(ErrorCode.INVALID_FIELD_COMBINATION);
    }
    private static LocalTime time(String value) {
        if (!value.matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]")) throw invalid();
        return LocalTime.parse(value);
    }
    private static LocalDate date(String value) {
        if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) throw invalid();
        LocalDate date = LocalDate.parse(value);
        if (date.getYear() < 1) throw invalid();
        return date;
    }
    private static Instant instant(String value) {
        if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}[Tt][0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]+)?(?:[Zz]|[+-][0-9]{2}:[0-9]{2})")) throw invalid();
        var dateTime = OffsetDateTime.parse(value);
        var instant = dateTime.toInstant().truncatedTo(ChronoUnit.MICROS);
        int utcYear = instant.atOffset(ZoneOffset.UTC).getYear();
        if (dateTime.getYear() < 1 || utcYear < 1 || utcYear > 9999) throw invalid();
        return instant;
    }
    private static ApiException invalid() { return new ApiException(ErrorCode.VALIDATION_ERROR); }
    @Override public String toString() { return "TimetableConfirmation[redacted]"; }
}
