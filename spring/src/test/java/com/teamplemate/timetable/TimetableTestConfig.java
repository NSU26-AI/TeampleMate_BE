package com.teamplemate.timetable;

import com.teamplemate.file.port.ObjectStoragePort;
import com.teamplemate.timetable.port.TimetableParsePort;
import com.teamplemate.timetable.port.TimetableParsePort.Event;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@TestConfiguration(proxyBeanMethods = false)
public class TimetableTestConfig {
    @Bean @Primary Storage timetableStorage() { return new Storage(); }
    @Bean @Primary Parser timetableParser() { return new Parser(); }

    public static class Storage implements ObjectStoragePort {
        final Map<String, byte[]> objects = new ConcurrentHashMap<>();
        final AtomicInteger reads = new AtomicInteger();
        final AtomicInteger closes = new AtomicInteger();
        volatile Runnable beforeRead = () -> { };
        volatile long lengthOverride = -1;
        volatile boolean transaction;
        public void requireConfigured() { }
        public void put(String key, String mime, byte[] content) { objects.put(key, content.clone()); }
        public void delete(String key) { objects.remove(key); }
        @Override public String presignGet(String key, java.time.Duration ttl) {
            throw new UnsupportedOperationException("시간표 테스트에서는 서명 URL을 사용하지 않습니다.");
        }
        public StoredObject open(String key) {
            reads.incrementAndGet(); transaction |= TransactionSynchronizationManager.isActualTransactionActive();
            beforeRead.run();
            byte[] bytes = objects.get(key);
            if (bytes == null) throw new IllegalStateException("private bucket key");
            return new StoredObject(new ByteArrayInputStream(bytes) {
                @Override public void close() throws IOException { closes.incrementAndGet(); super.close(); }
            }, lengthOverride < 0 ? bytes.length : lengthOverride);
        }
        void reset() {
            objects.clear(); reads.set(0); closes.set(0); beforeRead = () -> { };
            lengthOverride = -1; transaction = false;
        }
    }

    public static class Parser implements TimetableParsePort {
        final AtomicInteger calls = new AtomicInteger();
        volatile List<Event> events = validEvents();
        volatile RuntimeException failure;
        volatile CountDownLatch gate;
        volatile CountDownLatch entered = new CountDownLatch(1);
        volatile boolean transaction;
        volatile String thread;
        public List<Event> parse(String mime, byte[] bytes) {
            calls.incrementAndGet(); thread = Thread.currentThread().getName();
            transaction |= TransactionSynchronizationManager.isActualTransactionActive();
            entered.countDown();
            try { if (gate != null && !gate.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test gate timed out"); }
            catch (InterruptedException ex) { Thread.currentThread().interrupt(); throw new IllegalStateException(); }
            if (failure != null) throw failure;
            return events;
        }
        static List<Event> validEvents() { return List.of(new Event("알고리즘", 1, "09:00", "10:00", "101호")); }
        void reset() {
            calls.set(0); events = validEvents(); failure = null; gate = null;
            entered = new CountDownLatch(1); transaction = false; thread = null;
        }
    }
}
