package com.teamplemate.file;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.room.dto.RoomInput;
import com.teamplemate.room.service.RoomCreationService;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import com.teamplemate.shared.idempotency.IdempotencyService;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.user.service.UserService;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.time.OffsetDateTime;
import java.util.concurrent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@AutoConfigureMockMvc
@Import({PostgresTestConfig.class, TestObjectStorage.Config.class})
@ExtendWith(OutputCaptureExtension.class)
class TimetableUploadApiTest {
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired RoomCreationService rooms;
    @Autowired AccessTokens tokens;
    @Autowired IdempotencyService idempotency;
    @Autowired TestObjectStorage storage;
    private long user;
    private byte[] png;

    @BeforeEach
    void setup() throws Exception {
        storage.reset();
        user = users.signIn("upload-test-" + UUID.randomUUID(), "업로드시험");
        png = TestImages.image("png");
    }

    @ParameterizedTest
    @ValueSource(strings = {"png", "jpg", "jpeg", "PNG"})
    void storesPrivateTimetableAndReturnsOnlySixFileFields(String extension) throws Exception {
        boolean isPng = extension.equalsIgnoreCase("png");
        byte[] bytes = TestImages.image(isPng ? "png" : "jpeg");
        String mime = isPng ? "image/png" : "image/jpeg";
        String name = "시간표." + extension;
        var response = mvc.perform(builder(user, "success", part(name, mime, bytes)))
                .andExpect(status().isCreated()).andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse();
        JsonNode body = json.readTree(response.getContentAsString());
        assertThat(body.size()).isEqualTo(6);
        assertThat(body.get("id").isString()).isTrue();
        assertThat(body.get("kind").asString()).isEqualTo("TIMETABLE");
        assertThat(body.get("name").asString()).isEqualTo(name);
        assertThat(body.get("mimeType").asString()).isEqualTo(mime);
        assertThat(body.get("sizeBytes").asLong()).isEqualTo(bytes.length);
        assertThat(body.get("state").asString()).isEqualTo("UPLOADED");
        var row = jdbc.queryForMap("SELECT * FROM files WHERE id = ?", Long.parseLong(body.get("id").asString()));
        assertThat(row.get("owner_user_id")).isEqualTo(user);
        assertThat(row.get("room_id")).isNull();
        assertThat(row.get("retention_until")).isNull();
        String key = (String) row.get("storage_key");
        assertThat(key).matches("timetables/[0-9a-f-]{36}").doesNotContain(name, Long.toString(user) + "/");
        assertThat(storage.objects.get(key)).isEqualTo(bytes);
        assertThat(body.toString()).doesNotContain(key, "storage", "ownerUserId", "roomId");
    }

    @Test
    void sameKeyReplaysWithoutAnotherObjectPutAndDifferentContentIs409() throws Exception {
        JsonNode first = upload("same", png);
        assertThat(upload("same", png)).isEqualTo(first);
        error(mvc.perform(builder(user, "same", part("시간표.png", "image/png", TestImages.image("jpeg")))),
                415, "UNSUPPORTED_FILE_TYPE");
        byte[] changed = Arrays.copyOf(png, png.length + 1);
        error(mvc.perform(builder(user, "same", part("시간표.png", "image/png", changed))), 409, "IDEMPOTENCY_KEY_REUSED");
        error(mvc.perform(builder(user, "same", part("다른이름.png", "image/png", png))), 409, "IDEMPOTENCY_KEY_REUSED");
        assertThat(storage.puts.get()).isEqualTo(1);
        assertThat(storage.objects).hasSize(1);
        assertThat(fileCount()).isEqualTo(1);
        assertThat(recordCount()).isEqualTo(1);
    }

    @Test
    void sameKeyIsIsolatedByUser() throws Exception {
        JsonNode first = upload("same", png);
        long other = users.signIn("upload-other-" + UUID.randomUUID(), "다른사용자");
        var response = mvc.perform(builder(other, "same", part("시간표.png", "image/png", png)))
                .andExpect(status().isCreated()).andReturn().getResponse();
        assertThat(json.readTree(response.getContentAsString()).get("id")).isNotEqualTo(first.get("id"));
        assertThat(storage.objects).hasSize(2);
    }

    @Test
    void concurrentSameKeyIs409ThenReplaysWithoutAnotherPut() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        storage.beforePut = () -> {
            started.countDown();
            try { if (!release.await(15, TimeUnit.SECONDS)) throw new AssertionError("업로드 해제 시간 초과"); }
            catch (InterruptedException ex) { throw new AssertionError(ex); }
        };
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> upload("concurrent", png));
            try {
                assertThat(started.await(15, TimeUnit.SECONDS)).isTrue();
                var second = pool.submit(() -> {
                    error(mvc.perform(builder(user, "concurrent", part("시간표.png", "image/png", png))), 409, "REQUEST_IN_PROGRESS");
                    return true;
                });
                assertThat(second.get(5, TimeUnit.SECONDS)).isTrue();
                assertThat(fileCount()).isZero();
            } finally { release.countDown(); }
            JsonNode response = first.get(10, TimeUnit.SECONDS);
            assertThat(upload("concurrent", png)).isEqualTo(response);
        }
        assertThat(storage.puts.get()).isEqualTo(1);
        assertThat(fileCount()).isEqualTo(1);
    }

    @Test
    void remoteFailureRollsBackMetadataAndRecordAndCompensatesPotentialObject() throws Exception {
        storage.afterPut = () -> { throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE); };
        error(mvc.perform(builder(user, "remote-fail", part("시간표.png", "image/png", png))), 503, "DEPENDENCY_UNAVAILABLE");
        assertThat(fileCount()).isZero(); assertThat(recordCount()).isZero();
        assertThat(storage.objects).isEmpty(); assertThat(storage.deletes.get()).isEqualTo(1);
        storage.afterPut = () -> { };
        upload("remote-fail", png);
        assertThat(fileCount()).isEqualTo(1); assertThat(storage.objects).hasSize(1);
    }

    @Test
    void databaseCommitFailureRollsBackAndDeletesObject() throws Exception {
        storage.afterPut = () -> TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void beforeCommit(boolean readOnly) { throw new IllegalStateException("private provider detail"); }
        });
        var response = error(mvc.perform(builder(user, "db-fail", part("시간표.png", "image/png", png))), 500, "INTERNAL_ERROR");
        assertThat(response.getContentAsString()).doesNotContain("private provider detail");
        assertThat(fileCount()).isZero(); assertThat(recordCount()).isZero();
        assertThat(storage.objects).isEmpty(); assertThat(storage.deletes.get()).isEqualTo(1);
    }

    @Test
    void cleanupFailureNeverReturnsSuccessOrLogsInternalKey(CapturedOutput output) throws Exception {
        storage.afterPut = () -> { throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE); };
        storage.beforeDelete = () -> { throw new IllegalStateException("private storage key detail"); };
        error(mvc.perform(builder(user, "cleanup-fail", part("시간표.png", "image/png", png))), 503, "DEPENDENCY_UNAVAILABLE");
        assertThat(fileCount()).isZero(); assertThat(recordCount()).isZero();
        assertThat(output.getAll()).contains("업로드 보상 정리에 실패").doesNotContain("private storage key detail");
        for (String key : storage.objects.keySet()) assertThat(output.getAll()).doesNotContain(key);
    }

    @Test
    void missingStorageConfigFailsBeforePutAndDoesNotLeaveMetadataOrCleanupWarning(CapturedOutput output) throws Exception {
        storage.beforeConfigure = () -> { throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE); };
        error(mvc.perform(builder(user, "not-configured", part("시간표.png", "image/png", png))), 503, "DEPENDENCY_UNAVAILABLE");
        assertThat(fileCount()).isZero(); assertThat(recordCount()).isZero();
        assertThat(storage.puts.get()).isZero(); assertThat(storage.deletes.get()).isZero();
        assertThat(output.getAll()).doesNotContain("업로드 보상 정리에 실패");
    }

    @Test
    void databaseGuardsOwnershipPrivateKindAndStorageKeyUniqueness() throws Exception {
        long id = Long.parseLong(upload("schema", png).get("id").asString());
        var before = jdbc.queryForMap("SELECT * FROM files WHERE id = ?", id);
        assertThatThrownBy(() -> jdbc.update("UPDATE files SET owner_user_id = ? WHERE id = ?", Long.MAX_VALUE, id))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE files SET kind = 'ASSIGNMENT' WHERE id = ?", id))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE files SET state = 'PUBLIC' WHERE id = ?", id))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO files(owner_user_id, room_id, kind, storage_key, original_name, mime_type,
                    size_bytes, state, created_at, updated_at)
                SELECT owner_user_id, room_id, kind, storage_key, original_name, mime_type,
                    size_bytes, state, created_at, updated_at FROM files WHERE id = ?
                """, id)).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.queryForMap("SELECT * FROM files WHERE id = ?", id)).isEqualTo(before);
    }

    @Test
    void withdrawnUserCannotReplayOrUploadAndMissingUserIs401() throws Exception {
        upload("withdrawn", png);
        jdbc.update("UPDATE users SET status = 'WITHDRAWN' WHERE id = ?", user);
        error(mvc.perform(builder(user, "withdrawn", part("시간표.png", "image/png", png))), 401, "UNAUTHENTICATED");
        error(mvc.perform(builder(Long.MAX_VALUE, "missing", part("시간표.png", "image/png", png))), 401, "UNAUTHENTICATED");
        assertThat(storage.puts.get()).isEqualTo(1);
    }

    @Test
    void missingOrInvalidJwtAndIdentitySpoofingCannotUploadAsAnotherUser() throws Exception {
        error(mvc.perform(multipart("/api/v1/files").file(part("時間표.png", "image/png", png)).param("kind", "TIMETABLE")
                .header("Idempotency-Key", "none").header("X-User-Id", user)), 401, "UNAUTHENTICATED");
        error(mvc.perform(multipart("/api/v1/files").file(part("時間표.png", "image/png", png)).param("kind", "TIMETABLE")
                .header("Idempotency-Key", "bad").header("Authorization", "Bearer invalid")), 401, "UNAUTHENTICATED");
        long other = users.signIn("upload-spoof-" + UUID.randomUUID(), "다른사용자");
        mvc.perform(builder(other, "spoof", part("시간표.png", "image/png", png)).header("X-User-Id", user)).andExpect(status().isCreated());
        assertThat(fileCount()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM files WHERE owner_user_id = ?", Integer.class, other)).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "1"})
    void roomIdIsForbiddenEvenWhenEmpty(String room) throws Exception {
        error(mvc.perform(builder(user, "room", part("시간표.png", "image/png", png)).param("roomId", room)), 400, "INVALID_FIELD_COMBINATION");
        assertNoWrite();
    }

    @ParameterizedTest
    @ValueSource(strings = {"pdf", "webp", "hwp", "gif", "svg"})
    void excludedExtensionsAre415(String extension) throws Exception {
        error(mvc.perform(builder(user, "type", part("시간표." + extension, "image/png", png))), 415, "UNSUPPORTED_FILE_TYPE");
        assertNoWrite();
    }

    @Test
    void requiresMatchingMimeMagicAndReadableHeader() throws Exception {
        for (MockMultipartFile part : List.of(part("시간표.png", "application/octet-stream", png),
                part("시간표.jpg", "image/jpeg", png), part("시간표.png", "image/png", new byte[]{1, 2, 3}),
                part("시간표.png", "image/png", Arrays.copyOf(png, 8)), part("시간표.png", null, png))) {
            error(mvc.perform(builder(user, "header", part)), 415, "UNSUPPORTED_FILE_TYPE");
        }
        error(mvc.perform(builder(user, "empty", part("시간표.png", "image/png", new byte[0]))), 400, "VALIDATION_ERROR");
        assertNoWrite();
    }

    @ParameterizedTest
    @ValueSource(strings = {"../시간표.png", "C:\\fake\\시간표.png", "가\n나.png", "", " "})
    void rejectsUnsafeDisplayNames(String name) throws Exception {
        error(mvc.perform(builder(user, "name", part(name, "image/png", png))), 400, "VALIDATION_ERROR");
        assertNoWrite();
    }

    @Test
    void enforcesTenMiBAndAcceptsBoundarySize() throws Exception {
        byte[] limit = Arrays.copyOf(png, 10 * 1024 * 1024);
        upload("boundary", limit);
        error(mvc.perform(builder(user, "oversize", part("시간표.png", "image/png", Arrays.copyOf(limit, limit.length + 1)))),
                413, "FILE_TOO_LARGE");
        assertThat(fileCount()).isEqualTo(1); assertThat(storage.puts.get()).isEqualTo(1);
    }

    @Test
    void rejectsUndefinedOrDuplicatePartsAndMissingFields() throws Exception {
        error(mvc.perform(builder(user, "extra", part("시간표.png", "image/png", png)).param("ownerUserId", Long.toString(user))), 400, "VALIDATION_ERROR");
        error(mvc.perform(builder(user, "dup", part("시간표.png", "image/png", png)).file(part("다른.png", "image/png", png))), 400, "VALIDATION_ERROR");
        error(mvc.perform(builder(user, "dup-kind", part("시간표.png", "image/png", png)).param("kind", "TIMETABLE")), 400, "VALIDATION_ERROR");
        error(mvc.perform(multipart("/api/v1/files").file(part("시간표.png", "image/png", png)).header("Authorization", bearer(user))
                .header("Idempotency-Key", "missing-kind")), 400, "VALIDATION_ERROR");
        error(mvc.perform(multipart("/api/v1/files").param("kind", "TIMETABLE").header("Authorization", bearer(user))
                .header("Idempotency-Key", "missing-file")), 400, "VALIDATION_ERROR");
        error(mvc.perform(post("/api/v1/files").header("Authorization", bearer(user)).header("Idempotency-Key", "json")
                .contentType("application/json").content("{}")), 415, "UNSUPPORTED_FILE_TYPE");
        assertNoWrite();
    }

    @Test
    void validatesRequiredKeyAndUnsupportedKindsWithoutWriting() throws Exception {
        error(mvc.perform(multipart("/api/v1/files").file(part("시간표.png", "image/png", png)).param("kind", "TIMETABLE")
                .header("Authorization", bearer(user))), 400, "VALIDATION_ERROR");
        for (String key : List.of("", " ", "x".repeat(101), "bad\tkey")) {
            error(mvc.perform(builder(user, key, part("시간표.png", "image/png", png))), 400, "VALIDATION_ERROR");
        }
        for (String kind : List.of("ASSIGNMENT", "RUBRIC", "unknown")) {
            error(mvc.perform(multipart("/api/v1/files").file(part("시간표.png", "image/png", png)).param("kind", kind)
                    .header("Authorization", bearer(user)).header("Idempotency-Key", "kind")),
                    400, "VALIDATION_ERROR");
        }
        assertNoWrite();
    }

    @Test
    void uploadsAssignmentAndRubricDocumentsForRoomMembers() throws Exception {
        long roomId = Long.parseLong(rooms.create(user, UUID.randomUUID().toString(), new RoomInput("과제 업로드",
                OffsetDateTime.parse("2027-01-01T00:00:00Z"), "Asia/Seoul", "방장", true, true)).body().id());
        byte[] pdf = "%PDF-1.7\n%%EOF".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        for (String kind : List.of("ASSIGNMENT", "RUBRIC")) {
            var response = mvc.perform(multipart("/api/v1/files").file(part("안내문.pdf", "application/pdf", pdf))
                            .param("kind", kind).param("roomId", Long.toString(roomId))
                            .header("Authorization", bearer(user)).header("Idempotency-Key", UUID.randomUUID().toString()))
                    .andExpect(status().isCreated()).andReturn().getResponse();
            JsonNode body = json.readTree(response.getContentAsString());
            long id = Long.parseLong(body.get("id").asString());
            var row = jdbc.queryForMap("SELECT kind, room_id, storage_key FROM files WHERE id = ?", id);
            assertThat(row.get("kind")).isEqualTo(kind);
            assertThat(row.get("room_id")).isEqualTo(roomId);
            assertThat(storage.objects.get(row.get("storage_key"))).isEqualTo(pdf);
        }
    }

    private void assertNoWrite() { assertThat(fileCount()).isZero(); assertThat(recordCount()).isZero(); assertThat(storage.puts.get()).isZero(); }
    private int fileCount() { return jdbc.queryForObject("SELECT count(*) FROM files WHERE owner_user_id = ?", Integer.class, user); }
    private int recordCount() { return jdbc.queryForObject("SELECT count(*) FROM idempotency_records WHERE scope = ?", Integer.class,
            idempotency.scope("user:" + user, "POST", "/api/v1/files")); }
    private String bearer(long actor) { return "Bearer " + tokens.issue(actor).accessToken(); }
    private MockMultipartFile part(String name, String mime, byte[] bytes) { return new MockMultipartFile("file", name, mime, bytes); }
    private MockMultipartHttpServletRequestBuilder builder(long actor, String key, MockMultipartFile file) {
        var request = multipart("/api/v1/files").file(file);
        request.param("kind", "TIMETABLE").header("Authorization", bearer(actor)).header("Idempotency-Key", key);
        return request;
    }
    private JsonNode upload(String key, byte[] bytes) throws Exception {
        return json.readTree(mvc.perform(builder(user, key, part("시간표.png", "image/png", bytes))).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString());
    }
    private org.springframework.mock.web.MockHttpServletResponse error(ResultActions result, int status, String code) throws Exception {
        var response = result.andExpect(status().is(status)).andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.fieldErrors").isArray()).andReturn().getResponse();
        JsonNode body = json.readTree(response.getContentAsString());
        assertThat(body.size()).isEqualTo(4);
        assertThat(body.get("requestId").asString()).isEqualTo(response.getHeader("X-Request-Id"));
        return response;
    }
}
