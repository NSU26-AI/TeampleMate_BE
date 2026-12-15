package com.teamplemate.file.port;

import java.io.InputStream;
import java.io.IOException;

public interface ObjectStoragePort {
    void requireConfigured();
    void put(String key, String mimeType, byte[] content);
    void delete(String key);
    StoredObject open(String key);

    record StoredObject(InputStream stream, long sizeBytes) implements AutoCloseable {
        @Override public void close() throws IOException { stream.close(); }
        @Override public String toString() { return "StoredObject[redacted]"; }
    }
}
