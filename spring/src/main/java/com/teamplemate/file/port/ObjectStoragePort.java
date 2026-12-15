package com.teamplemate.file.port;

import java.io.InputStream;
import java.io.IOException;

public interface ObjectStoragePort {
    void requireConfigured();
    void put(String key, String mimeType, byte[] content);
    void delete(String key);

    /**
     * 비공개 객체를 짧은 시간 동안만 내려받을 수 있는 presigned GET URL을 만든다.
     * AI 서버가 녹음을 처리용으로 받을 때 쓰며, 이 URL은 로그·응답·DB에 남기지 않는다.
     *
     * @param ttl 유효 시간(0 초과 1시간 이하). 벗어나면 IllegalArgumentException
     */
    String presignGet(String key, java.time.Duration ttl);

    StoredObject open(String key);

    record StoredObject(InputStream stream, long sizeBytes) implements AutoCloseable {
        @Override public void close() throws IOException { stream.close(); }
        @Override public String toString() { return "StoredObject[redacted]"; }
    }
}
