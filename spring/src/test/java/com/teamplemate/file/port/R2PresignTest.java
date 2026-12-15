package com.teamplemate.file.port;

import static org.assertj.core.api.Assertions.*;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.net.URI;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** presigned GET URL이 만료·서명 파라미터를 갖고, 비밀값을 평문으로 담지 않는지 확인한다(네트워크 호출 없음). */
class R2PresignTest {
    private final R2Properties properties = new R2Properties("0".repeat(32), "test-access", "test-secret-not-real", "private-test");

    @Test
    void presignGetHasExpiry() {
        var presigner = R2ObjectStorage.buildPresigner(properties, URI.create("https://" + "0".repeat(32) + ".r2.cloudflarestorage.com"));
        var storage = new R2ObjectStorage(properties, null, presigner);
        String url = storage.presignGet("recordings/2026/abc", Duration.ofMinutes(10));
        assertThat(url).contains("/private-test/recordings/2026/abc")
                .contains("X-Amz-Expires=600", "X-Amz-Signature=", "X-Amz-Algorithm=AWS4-HMAC-SHA256", "X-Amz-Date=");
        // 접근 키 ID는 서명 Credential에 들어가는 공개 값이지만 비밀 키는 URL 어디에도 없어야 한다
        assertThat(url).doesNotContain(properties.secretAccessKey());
    }

    @Test
    void presignRejectsNonPositiveOrTooLongTtl() {
        var presigner = R2ObjectStorage.buildPresigner(properties, URI.create("https://" + "0".repeat(32) + ".r2.cloudflarestorage.com"));
        var storage = new R2ObjectStorage(properties, null, presigner);
        assertThatThrownBy(() -> storage.presignGet("k", Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> storage.presignGet("k", Duration.ofHours(2))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void presignFailsClosedWhenNotConfigured() {
        var missing = new R2ObjectStorage(new R2Properties("", "", "", ""));
        assertThatThrownBy(() -> missing.presignGet("k", Duration.ofMinutes(1))).isInstanceOfSatisfying(ApiException.class,
                ex -> assertThat(ex.code()).isEqualTo(ErrorCode.DEPENDENCY_UNAVAILABLE));
    }
}
