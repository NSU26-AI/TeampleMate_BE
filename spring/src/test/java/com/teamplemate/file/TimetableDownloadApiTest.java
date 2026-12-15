package com.teamplemate.file;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.user.service.UserService;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.ContentDisposition;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@AutoConfigureMockMvc
@Import({PostgresTestConfig.class, TestObjectStorage.Config.class})
class TimetableDownloadApiTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired JsonMapper json;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired RoomCreationService creation;
    @Autowired TestObjectStorage storage;
    @MockitoSpyBean Clock clock;
    private long owner;
    private long other;
    private long fileId;
    private byte[] bytes;
    private String storageKey;
    private final String name = "팀 \"최종\" 시간표.png";

    @BeforeEach
    void setup() throws Exception {
        storage.reset();
        owner = users.signIn("file-reader-" + UUID.randomUUID(), "파일소유자");
        other = users.signIn("file-other-" + UUID.randomUUID(), "다른사용자");
        bytes = TestImages.image("png");
        var response = mvc.perform(multipart("/api/v1/files").file(new MockMultipartFile("file", name, "image/png", bytes))
                        .param("kind", "TIMETABLE").header("Authorization", bearer(owner))
                        .header("Idempotency-Key", UUID.randomUUID().toString()))
                .andExpect(status().isCreated()).andReturn().getResponse();
        fileId = Long.parseLong(json.readTree(response.getContentAsString()).get("id").asString());
        storageKey = jdbc.queryForObject("SELECT storage_key FROM files WHERE id = ?", String.class, fileId);
    }

    @Test
    void ownerReceivesOriginalBytesAndSafeAttachmentHeadersAndStreamIsClosed() throws Exception {
        var before = jdbc.queryForMap("SELECT * FROM files WHERE id = ?", fileId);
        var response = request(Long.toString(fileId), owner).andExpect(status().isOk())
                .andExpect(content().contentType("application/octet-stream")).andExpect(content().bytes(bytes))
                .andExpect(header().string("Content-Length", Long.toString(bytes.length)))
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff")).andExpect(header().doesNotExist("Location"))
                .andReturn().getResponse();
        var disposition = ContentDisposition.parse(response.getHeader("Content-Disposition"));
        assertThat(disposition.getType()).isEqualTo("attachment");
        assertThat(disposition.getFilename()).isEqualTo(name);
        assertThat(response.getHeader("Content-Disposition")).contains("filename*=UTF-8''");
        assertThat(response.getHeaderNames().stream().map(response::getHeader)).noneMatch(value -> value.contains(storageKey));
        assertThat(storage.opens.get()).isEqualTo(1);
        assertThat(storage.closes.get()).isEqualTo(1);
        assertThat(jdbc.queryForMap("SELECT * FROM files WHERE id = ?", fileId)).isEqualTo(before);
    }

    @Test
    void anotherUserAndEvenSameRoomOwnerCannotReadTimetable() throws Exception {
        long room = Long.parseLong(creation.create(other, UUID.randomUUID().toString(), new RoomInput("권한 확인 방",
                OffsetDateTime.parse("2027-01-01T00:00:00Z"), "Asia/Seoul", "방장별명", true, true)).body().id());
        jdbc.update("""
                INSERT INTO room_members(room_id, user_id, nickname, role, status, schedule_consent_at,
                    contribution_notice_at, joined_at, created_at, updated_at)
                VALUES (?, ?, '업로더', 'MEMBER', 'ACTIVE', now(), now(), now(), now(), now())
                """, room, owner);
        error(request(Long.toString(fileId), other), 404, "RESOURCE_NOT_FOUND");
        error(mvc.perform(get(path()).header("Authorization", bearer(other)).header("X-User-Id", owner)
                .param("ownerUserId", Long.toString(owner))), 404, "RESOURCE_NOT_FOUND");
        assertThat(storage.opens.get()).isZero();

        jdbc.update("UPDATE files SET kind = 'ASSIGNMENT', room_id = ? WHERE id = ?", room, fileId);
        long outsider = users.signIn("file-outsider-" + UUID.randomUUID(), "외부 사용자");
        request(Long.toString(fileId), outsider).andExpect(status().isForbidden());
        request(Long.toString(fileId), owner).andExpect(status().isOk()).andExpect(content().bytes(bytes));
        request(Long.toString(fileId), other).andExpect(status().isOk()).andExpect(content().bytes(bytes));
        assertThat(storage.opens.get()).isEqualTo(2);
        assertThat(storage.closes.get()).isEqualTo(2);
    }

    @Test
    void missingIdAndOtherUsersFileHaveSamePublicError() throws Exception {
        var missing = error(request(Long.toString(Long.MAX_VALUE), owner), 404, "RESOURCE_NOT_FOUND");
        var hidden = error(request(Long.toString(fileId), other), 404, "RESOURCE_NOT_FOUND");
        assertThat(json.readTree(missing.getContentAsString()).get("message"))
                .isEqualTo(json.readTree(hidden.getContentAsString()).get("message"));
        assertThat(storage.opens.get()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "01", "+1", "abc", "1.5", " ", "9223372036854775808"})
    void invalidIdIs400WithoutStorageAccess(String id) throws Exception {
        error(request(id, owner), 400, "VALIDATION_ERROR");
        assertThat(storage.opens.get()).isZero();
    }

    @Test
    void anonymousInvalidJwtMissingAndWithdrawnUsersCannotRead() throws Exception {
        error(mvc.perform(get(path()).header("X-User-Id", owner)), 401, "UNAUTHENTICATED");
        error(mvc.perform(get(path()).header("Authorization", "Bearer invalid")), 401, "UNAUTHENTICATED");
        error(request(Long.toString(fileId), Long.MAX_VALUE), 401, "UNAUTHENTICATED");
        jdbc.update("UPDATE users SET status = 'WITHDRAWN' WHERE id = ?", owner);
        error(request(Long.toString(fileId), owner), 401, "UNAUTHENTICATED");
        assertThat(storage.opens.get()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"UPLOADED", "PROCESSING", "READY"})
    void ownerCanReadOriginalInUsableStates(String state) throws Exception {
        jdbc.update("UPDATE files SET state = ? WHERE id = ?", state, fileId);
        request(Long.toString(fileId), owner).andExpect(status().isOk()).andExpect(content().bytes(bytes));
        assertThat(storage.closes.get()).isEqualTo(1);
    }

    @Test
    void rejectedFileIs404BeforeRemoteAccess() throws Exception {
        jdbc.update("UPDATE files SET state = 'REJECTED' WHERE id = ?", fileId);
        error(request(Long.toString(fileId), owner), 404, "RESOURCE_NOT_FOUND");
        assertThat(storage.opens.get()).isZero();
    }

    @ParameterizedTest
    @ValueSource(longs = {-1000, 0, 1000})
    void retentionBoundaryUsesServerClock(long nanos) throws Exception {
        Instant now = Instant.parse("2026-12-15T10:00:00Z");
        doReturn(now).when(clock).instant();
        jdbc.update("UPDATE files SET retention_until = ? WHERE id = ?", Timestamp.from(now.plusNanos(nanos)), fileId);
        if (nanos > 0) request(Long.toString(fileId), owner).andExpect(status().isOk());
        else {
            error(request(Long.toString(fileId), owner), 404, "RESOURCE_NOT_FOUND");
            assertThat(storage.opens.get()).isZero();
        }
    }

    @Test
    void remoteFailureAndMissingObjectAre503WithoutPrivateKeyOrAttachmentHeaders() throws Exception {
        storage.beforeOpen = () -> { throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE); };
        var first = error(request(Long.toString(fileId), owner), 503, "DEPENDENCY_UNAVAILABLE");
        assertThat(first.getHeader("Content-Disposition")).isNull();
        storage.beforeOpen = () -> { };
        storage.objects.remove(storageKey);
        error(request(Long.toString(fileId), owner), 503, "DEPENDENCY_UNAVAILABLE");
    }

    @Test
    void lengthMismatchClosesRemoteStreamBefore503Response() throws Exception {
        storage.lengthOverride = bytes.length + 1;
        error(request(Long.toString(fileId), owner), 503, "DEPENDENCY_UNAVAILABLE");
        assertThat(storage.opens.get()).isEqualTo(1); assertThat(storage.closes.get()).isEqualTo(1);
    }

    @Test
    void headAuthorizesAndReturnsMetadataWithoutOpeningRemoteStream() throws Exception {
        mvc.perform(head(path()).header("Authorization", bearer(owner))).andExpect(status().isOk())
                .andExpect(content().string("")).andExpect(header().string("Content-Length", Long.toString(bytes.length)))
                .andExpect(header().exists("Content-Disposition"));
        mvc.perform(head(path()).header("Authorization", bearer(other))).andExpect(status().isNotFound());
        assertThat(storage.opens.get()).isZero();
    }

    @Test
    void rangeDoesNotConsumeStreamBeforeFullDownload() throws Exception {
        mvc.perform(get(path()).header("Authorization", bearer(owner)).header("Range", "bytes=0-2"))
                .andExpect(status().isOk()).andExpect(content().bytes(bytes));
        assertThat(storage.opens.get()).isEqualTo(1); assertThat(storage.closes.get()).isEqualTo(1);
    }

    @Test
    void corsExposesAttachmentForAllowedFrontendAndRejectsOtherOriginBeforeRead() throws Exception {
        mvc.perform(get(path()).header("Authorization", bearer(owner)).header("Origin", "https://app.example.test"))
                .andExpect(status().isOk())
                .andExpect(header().string("Access-Control-Expose-Headers", org.hamcrest.Matchers.containsString("Content-Disposition")));
        int opens = storage.opens.get();
        error(mvc.perform(get(path()).header("Authorization", bearer(owner)).header("Origin", "https://evil.test")), 403, "FORBIDDEN");
        assertThat(storage.opens.get()).isEqualTo(opens);
    }

    @Test
    void reportFilesRemainHiddenUntilTheirAccessRulesExist() throws Exception {
        long room = Long.parseLong(creation.create(owner, UUID.randomUUID().toString(), new RoomInput("보고서 방",
                OffsetDateTime.parse("2027-01-01T00:00:00Z"), "Asia/Seoul", "방장별명", true, true)).body().id());
        jdbc.update("UPDATE files SET kind = 'REPORT', room_id = ? WHERE id = ?", room, fileId);
        error(request(Long.toString(fileId), owner), 404, "RESOURCE_NOT_FOUND");
        error(request(Long.toString(fileId), other), 404, "RESOURCE_NOT_FOUND");
        assertThat(storage.opens.get()).isZero();
    }

    @Test
    void invalidStoredDisplayNameCannotInjectResponseHeaders() throws Exception {
        jdbc.update("UPDATE files SET original_name = ? WHERE id = ?", "bad\r\nX-Injected: true.png", fileId);
        var response = error(request(Long.toString(fileId), owner), 503, "DEPENDENCY_UNAVAILABLE");
        assertThat(response.getHeader("X-Injected")).isNull(); assertThat(storage.opens.get()).isZero();
    }

    private String bearer(long user) { return "Bearer " + tokens.issue(user).accessToken(); }
    private String path() { return "/api/v1/files/" + fileId + "/content"; }
    private ResultActions request(String id, long user) throws Exception {
        return mvc.perform(get("/api/v1/files/{fileId}/content", id).header("Authorization", bearer(user)));
    }
    private org.springframework.mock.web.MockHttpServletResponse error(ResultActions result, int status, String code) throws Exception {
        var response = result.andExpect(status().is(status)).andExpect(jsonPath("$.code").value(code)).andReturn().getResponse();
        if (!response.getContentAsString().isEmpty()) {
            JsonNode body = json.readTree(response.getContentAsString());
            assertThat(body.size()).isEqualTo(4);
            assertThat(body.get("requestId").asString()).isEqualTo(response.getHeader("X-Request-Id"));
        }
        assertThat(new String(response.getContentAsByteArray(), StandardCharsets.UTF_8)).doesNotContain(storageKey);
        return response;
    }
}
