package com.teamplemate.file.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teamplemate.shared.error.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

class AssignmentDocumentTest {
    @Test
    void acceptsPdfWithExpectedSignatureAndDigest() {
        byte[] content = "%PDF-1.7\n%%EOF".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        var file = new MockMultipartFile("file", "assignment.pdf", "application/pdf", content);

        var result = AssignmentDocument.read(file);

        assertThat(result.mimeType()).isEqualTo("application/pdf");
        assertThat(result.content()).containsExactly(content);
        assertThat(result.sha256()).hasSize(64);
    }

    @Test
    void rejectsFileWithMismatchBetweenExtensionAndMime() {
        var file = new MockMultipartFile("file", "assignment.pdf", "image/png", "%PDF-1.7\n%%EOF".getBytes());

        assertThatThrownBy(() -> AssignmentDocument.read(file)).isInstanceOf(ApiException.class);
    }
}
