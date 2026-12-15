package com.teamplemate.assignment.port;

import com.teamplemate.assignment.dto.AssignmentResponse.AssignmentContent;
import com.teamplemate.assignment.dto.AssignmentResponse.Deadline;
import com.teamplemate.assignment.dto.AssignmentResponse.Deliverable;
import com.teamplemate.assignment.dto.AssignmentResponse.Rubric;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
public class HttpAssignmentExtractionAdapter implements AssignmentExtractionPort {
    private static final int RESPONSE_LIMIT = 256 * 1024;
    private final RestClient ai;
    private final JsonMapper json;
    public HttpAssignmentExtractionAdapter(RestClient aiRestClient, JsonMapper json) { this.ai = aiRestClient; this.json = json; }

    @Override
    public AssignmentContent extract(String sourceText, List<AssignmentSourcePort.SourceFile> files) {
        var input = new Request(sourceText, files.stream().map(file -> new SourceFile(file.role(), file.mimeType(),
                Base64.getEncoder().encodeToString(file.content()))).toList());
        try {
            return ai.post().uri("/internal/v1/assignment-extractions").contentType(MediaType.APPLICATION_JSON)
                    .body(input).exchange((request, response) -> {
                        int status = response.getStatusCode().value();
                        byte[] raw = response.getBody().readNBytes(RESPONSE_LIMIT + 1);
                        if (raw.length > RESPONSE_LIMIT) throw new ApiException(ErrorCode.EXTRACTION_FAILED);
                        JsonNode body = json.readTree(raw);
                        if (status == 422) throw new ApiException(ErrorCode.EXTRACTION_FAILED);
                        if (status != 200 || body == null || !body.isObject() || !body.has("result")) {
                            throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
                        }
                        JsonNode result = body.get("result");
                        if (result == null || !result.isObject()) throw new ApiException(ErrorCode.EXTRACTION_FAILED);
                        var deadlines = result.path("intermediateDeadlines").isArray()
                                ? json.convertValue(result.path("intermediateDeadlines"),
                                        new tools.jackson.core.type.TypeReference<List<Deadline>>() { }) : List.<Deadline>of();
                        var deliverables = result.path("deliverables").isArray()
                                ? json.convertValue(result.path("deliverables"),
                                        new tools.jackson.core.type.TypeReference<List<Deliverable>>() { }) : List.<Deliverable>of();
                        var rubrics = result.path("rubricItems").isArray()
                                ? json.convertValue(result.path("rubricItems"),
                                        new tools.jackson.core.type.TypeReference<List<Rubric>>() { }) : List.<Rubric>of();
                        return new AssignmentContent(text(result.get("title")), text(result.get("goal")), instant(result.get("deadlineAt")), deadlines, deliverables, rubrics);
                    });
        } catch (ApiException ex) { throw ex; }
        catch (RuntimeException ex) { throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE); }
    }

    private static String text(JsonNode node) { return node == null || node.isNull() ? null : node.isString() ? node.asString() : null; }
    private static java.time.Instant instant(JsonNode node) {
        String value = text(node);
        if (value == null) return null;
        try { return OffsetDateTime.parse(value).toInstant(); }
        catch (RuntimeException ex) { throw new ApiException(ErrorCode.EXTRACTION_FAILED); }
    }
    private record Request(String sourceText, List<SourceFile> files) {
        @Override public String toString() { return "AssignmentExtractionRequest[redacted]"; }
    }
    private record SourceFile(String role, String mimeType, String contentBase64) {
        @Override public String toString() { return "SourceFile[redacted]"; }
    }
}
