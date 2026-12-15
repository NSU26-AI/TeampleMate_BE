package com.teamplemate.file;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.teamplemate.BFakePortConfig;
import com.teamplemate.PostgresTestConfig;
import com.teamplemate.shared.port.FakeCurrentMemberPort;
import com.teamplemate.shared.security.AccessTokens;
import com.teamplemate.user.service.UserService;
import com.teamplemate.vote.VoteRows;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** kind=RECORDING 업로드: 형식 검증, 방 구성원 확인, 저장 키 규칙. */
@SpringBootTest
@AutoConfigureMockMvc
@Import({PostgresTestConfig.class, TestObjectStorage.Config.class, BFakePortConfig.class})
class RecordingUploadApiTest {
    @Autowired MockMvc mvc;
    @Autowired JsonMapper json;
    @Autowired JdbcTemplate jdbc;
    @Autowired UserService users;
    @Autowired AccessTokens tokens;
    @Autowired TestObjectStorage storage;
    @Autowired FakeCurrentMemberPort currentMember;
    private long user;
    private long roomId;

    @BeforeEach
    void setup() {
        storage.reset();
        currentMember.clear();
        VoteRows.clear(jdbc);
        roomId = VoteRows.room(jdbc);
        user = users.signIn("rec-test-" + UUID.randomUUID(), "녹음시험");
        currentMember.signIn(roomId, 1L, false);
    }

    private static byte[] m4a() { return new byte[]{0, 0, 0, 0x20, 'f', 't', 'y', 'p', 'M', '4', 'A', ' '}; }
    private static byte[] mp3() { return new byte[]{'I', 'D', '3', 3, 0, 0, 0, 0, 0, 0}; }
    private static byte[] wav() { return new byte[]{'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'A', 'V', 'E'}; }

    @ParameterizedTest
    @CsvSource({"회의.m4a,audio/mp4", "회의.m4a,audio/x-m4a", "회의.mp3,audio/mpeg", "회의.wav,audio/wav", "회의.WAV,audio/x-wav"})
    void recordingUploadSucceeds(String name, String mime) throws Exception {
        byte[] bytes = name.toLowerCase().endsWith("m4a") ? m4a() : name.toLowerCase().endsWith("mp3") ? mp3() : wav();
        var response = mvc.perform(builder("ok-" + name + mime, part(name, mime, bytes), String.valueOf(roomId)))
                .andExpect(status().isCreated()).andReturn().getResponse();
        JsonNode body = json.readTree(response.getContentAsString());
        assertThat(body.size()).isEqualTo(6);
        assertThat(body.get("kind").asString()).isEqualTo("RECORDING");
        assertThat(body.get("state").asString()).isEqualTo("UPLOADED");
        assertThat(body.get("sizeBytes").asLong()).isEqualTo(bytes.length);
        assertThat(response.getContentAsString()).doesNotContain("recordings/", "storage");
        var row = jdbc.queryForMap("SELECT * FROM files WHERE id = ?", Long.parseLong(body.get("id").asString()));
        assertThat(row.get("room_id")).isEqualTo(roomId);
        assertThat(row.get("owner_user_id")).isEqualTo(user);
        assertThat((String) row.get("storage_key")).matches("recordings/[0-9]{4}/[0-9a-f-]{36}");
        assertThat(storage.objects).containsKey((String) row.get("storage_key"));
    }

    @Test
    void wrongSignatureRejected() throws Exception {
        byte[] text = "그냥 텍스트 파일".getBytes(StandardCharsets.UTF_8);
        mvc.perform(builder("sig", part("회의.mp3", "audio/mpeg", text), String.valueOf(roomId)))
                .andExpect(status().isUnsupportedMediaType());
        assertThat(storage.puts.get()).isZero();
        // 확장자와 서명이 서로 다른 형식인 경우도 거절한다
        mvc.perform(builder("sig2", part("회의.wav", "audio/wav", mp3()), String.valueOf(roomId)))
                .andExpect(status().isUnsupportedMediaType());
    }

    @Test
    void mimeMustMatchExtension() throws Exception {
        mvc.perform(builder("mime", part("회의.mp3", "audio/wav", mp3()), String.valueOf(roomId)))
                .andExpect(status().isUnsupportedMediaType());
        mvc.perform(builder("ext", part("회의.ogg", "audio/ogg", mp3()), String.valueOf(roomId)))
                .andExpect(status().isUnsupportedMediaType());
    }

    @Test
    void emptyFileRejected() throws Exception {
        mvc.perform(builder("empty", part("회의.mp3", "audio/mpeg", new byte[0]), String.valueOf(roomId)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void recordingRequiresRoomMember() throws Exception {
        // 구성원이 아닌 방: 방 포트가 403
        long otherRoom = VoteRows.room(jdbc);
        mvc.perform(builder("other", part("회의.mp3", "audio/mpeg", mp3()), String.valueOf(otherRoom)))
                .andExpect(status().isForbidden());
        assertThat(storage.puts.get()).isZero();
        // roomId 누락
        mvc.perform(builder("noroom", part("회의.mp3", "audio/mpeg", mp3()), null)).andExpect(status().isBadRequest());
        // 숫자가 아닌 roomId
        mvc.perform(builder("badroom", part("회의.mp3", "audio/mpeg", mp3()), "abc")).andExpect(status().isBadRequest());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM files WHERE kind = 'RECORDING'", Long.class)).isZero();
    }

    private MockMultipartFile part(String name, String mime, byte[] bytes) { return new MockMultipartFile("file", name, mime, bytes); }

    private MockMultipartHttpServletRequestBuilder builder(String key, MockMultipartFile file, String room) {
        var request = multipart("/api/v1/files").file(file);
        request.param("kind", "RECORDING").header("Authorization", "Bearer " + tokens.issue(user).accessToken())
                .header("Idempotency-Key", key);
        if (room != null) request.param("roomId", room);
        return request;
    }
}
