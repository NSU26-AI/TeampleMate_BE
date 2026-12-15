package com.teamplemate.timetable.port;

import com.teamplemate.shared.ai.AiServerProperties;
import com.teamplemate.timetable.service.TimetableDrafts;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
public class HttpTimetableParseAdapter implements TimetableParsePort {
    private static final int RESPONSE_LIMIT = 256 * 1024;
    private final RestClient ai;
    private final JsonMapper json;
    private final AiServerProperties properties;
    public HttpTimetableParseAdapter(RestClient aiRestClient, JsonMapper json, AiServerProperties properties) {
        this.ai = aiRestClient; this.json = json; this.properties = properties;
    }
    @Override
    public List<Event> parse(String mimeType, byte[] image) {
        try {
            if (properties.serviceToken() == null || properties.serviceToken().isBlank()) throw unavailable();
            return ai.post().uri("/internal/v1/timetable-parses").contentType(MediaType.APPLICATION_JSON)
                    .body(new Request(mimeType, Base64.getEncoder().encodeToString(image)))
                    .exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        if (status != 200 && status != 422) throw unavailable();
                        byte[] bytes = response.getBody().readNBytes(RESPONSE_LIMIT + 1);
                        if (bytes.length > RESPONSE_LIMIT) throw invalid();
                        JsonNode body = json.readTree(bytes);
                        if (status == 422) {
                            var code = body == null ? null : body.get("code");
                            if (code != null && code.isString()) {
                                if ("NO_VALID_CONTENT".equals(code.asString())) throw new ParseFailure(ParseFailure.Code.NO_VALID_CONTENT);
                                if ("EXTRACTION_FAILED".equals(code.asString())) throw invalid();
                            }
                            throw unavailable();
                        }
                        if (body == null || !body.isObject() || body.size() != 3 || !text(body.get("modelId"))
                                || !text(body.get("promptVersion")) || !body.has("events") || !body.get("events").isArray()) throw invalid();
                        var events = new ArrayList<Event>();
                        for (var item : body.get("events")) {
                            if (!item.isObject() || item.size() != 5 || !text(item.get("title"))
                                    || !text(item.get("startTime")) || !text(item.get("endTime"))
                                    || !item.has("dayOfWeek") || !item.get("dayOfWeek").isIntegralNumber()
                                    || !item.get("dayOfWeek").canConvertToInt() || !item.has("location")
                                    || (!item.get("location").isNull() && !text(item.get("location")))) throw invalid();
                            events.add(new Event(item.get("title").asString(), item.get("dayOfWeek").asInt(),
                                    item.get("startTime").asString(), item.get("endTime").asString(),
                                    item.get("location").isNull() ? null : item.get("location").asString()));
                        }
                        return TimetableDrafts.validate(events);
                    });
        } catch (ParseFailure ex) { throw ex; }
        catch (RuntimeException ex) { throw unavailable(); }
    }
    private static boolean text(JsonNode value) { return value != null && value.isString() && !value.asString().isBlank(); }
    private static ParseFailure invalid() { return new ParseFailure(ParseFailure.Code.EXTRACTION_FAILED); }
    private static ParseFailure unavailable() { return new ParseFailure(ParseFailure.Code.DEPENDENCY_UNAVAILABLE); }
    private record Request(String mimeType, String imageBase64) {
        @Override public String toString() { return "TimetableParseRequest[redacted]"; }
    }
}
