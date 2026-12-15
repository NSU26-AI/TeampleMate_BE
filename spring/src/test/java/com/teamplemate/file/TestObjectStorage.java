package com.teamplemate.file;

import com.teamplemate.file.port.ObjectStoragePort;
import java.util.Map;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

public class TestObjectStorage implements ObjectStoragePort {
    final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    public final AtomicInteger puts = new AtomicInteger();
    final AtomicInteger opens = new AtomicInteger();
    final AtomicInteger closes = new AtomicInteger();
    volatile long lengthOverride = -1;
    volatile Runnable beforeOpen = () -> { };
    final AtomicInteger deletes = new AtomicInteger();
    volatile Runnable beforeConfigure = () -> { };
    volatile Runnable beforePut = () -> { };
    volatile Runnable afterPut = () -> { };
    volatile Runnable beforeDelete = () -> { };

    @Override public void requireConfigured() { beforeConfigure.run(); }
    @Override public void put(String key, String mimeType, byte[] content) {
        puts.incrementAndGet(); beforePut.run(); objects.put(key, content.clone()); afterPut.run();
    }
    @Override public void delete(String key) { deletes.incrementAndGet(); beforeDelete.run(); objects.remove(key); }
    @Override public String presignGet(String key, java.time.Duration ttl) {
        return "https://test-storage.invalid/" + key + "?X-Amz-Expires=" + ttl.toSeconds();
    }
    @Override public StoredObject open(String key) {
        opens.incrementAndGet(); beforeOpen.run();
        byte[] bytes = objects.get(key);
        if (bytes == null) throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        return new StoredObject(new ByteArrayInputStream(bytes.clone()) {
            @Override public void close() throws IOException { closes.incrementAndGet(); super.close(); }
        }, lengthOverride < 0 ? bytes.length : lengthOverride);
    }
    public void reset() {
        objects.clear(); puts.set(0); deletes.set(0); opens.set(0); closes.set(0);
        lengthOverride = -1; beforeOpen = () -> { };
        beforeConfigure = () -> { }; beforePut = () -> { }; afterPut = () -> { }; beforeDelete = () -> { };
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class Config {
        @Bean @Primary TestObjectStorage testObjectStorage() { return new TestObjectStorage(); }
    }
}
