package com.teamplemate.file.port;

public interface ObjectStoragePort {
    void requireConfigured();
    void put(String key, String mimeType, byte[] content);
    void delete(String key);
}
