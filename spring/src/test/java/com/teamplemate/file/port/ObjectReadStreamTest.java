package com.teamplemate.file.port;

import static org.assertj.core.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.http.AbortableInputStream;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

class ObjectReadStreamTest {
    @Test
    void fullReadClosesStreamWithoutAbort() throws Exception {
        var closed = new AtomicInteger(); var aborted = new AtomicInteger();
        var input = new ByteArrayInputStream(new byte[]{1, 2, 3}) {
            @Override public void close() throws IOException { closed.incrementAndGet(); super.close(); }
        };
        try (var stream = stream(input, 3, aborted)) { assertThat(stream.readAllBytes()).containsExactly(1, 2, 3); }
        assertThat(closed.get()).isEqualTo(1); assertThat(aborted.get()).isZero();
    }

    @Test
    void shortReadThrowsGenericIOExceptionAndCloseAbortsOnce() throws Exception {
        var aborted = new AtomicInteger();
        var stream = stream(new ByteArrayInputStream(new byte[]{1}), 3, aborted);
        assertThatThrownBy(stream::readAllBytes).isInstanceOf(IOException.class).hasMessage("파일을 읽지 못했습니다.").hasNoCause();
        stream.close(); stream.close();
        assertThat(aborted.get()).isEqualTo(1);
    }

    @Test
    void providerReadErrorNeverRetainsPrivateDetailsAndEarlyCloseAborts() throws Exception {
        var aborted = new AtomicInteger();
        InputStream raw = new InputStream() {
            @Override public int read() throws IOException { throw new IOException("private bucket/key secret"); }
        };
        var stream = stream(raw, 3, aborted);
        assertThatThrownBy(stream::read).isInstanceOf(IOException.class).hasMessage("파일을 읽지 못했습니다.").hasNoCause();
        stream.close();
        assertThat(aborted.get()).isEqualTo(1);
    }

    private ObjectReadStream stream(InputStream input, long size, AtomicInteger aborted) {
        var source = new ResponseInputStream<>(GetObjectResponse.builder().contentLength(size).build(),
                AbortableInputStream.create(input, aborted::incrementAndGet));
        return new ObjectReadStream(source, size);
    }
}
