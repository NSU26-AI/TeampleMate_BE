package com.teamplemate.file.port;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

final class ObjectReadStream extends InputStream {
    private final ResponseInputStream<GetObjectResponse> source;
    private long remaining;
    private boolean closed;

    ObjectReadStream(ResponseInputStream<GetObjectResponse> source, long size) {
        this.source = source;
        this.remaining = size;
    }

    @Override
    public int read() throws IOException {
        if (closed) throw failure();
        if (remaining == 0) return -1;
        try {
            int value = source.read();
            if (value < 0) throw failure();
            remaining--;
            return value;
        } catch (IOException | SdkException ex) { throw failure(); }
    }

    @Override
    public int read(byte[] bytes, int offset, int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, bytes.length);
        if (closed) throw failure();
        if (length == 0) return 0;
        if (remaining == 0) return -1;
        try {
            int count = source.read(bytes, offset, (int) Math.min(length, remaining));
            if (count < 0) throw failure();
            remaining -= count;
            return count;
        } catch (IOException | SdkException ex) { throw failure(); }
    }

    @Override
    public void close() throws IOException {
        if (closed) return;
        closed = true;
        try {
            if (remaining > 0) source.abort();
            else source.close();
        } catch (IOException | SdkException ex) { throw failure(); }
    }

    private static IOException failure() { return new IOException("파일을 읽지 못했습니다."); }
}
