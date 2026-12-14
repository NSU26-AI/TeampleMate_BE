package com.teamplemate.shared.idempotency;

import static org.assertj.core.api.Assertions.*;

import com.teamplemate.PostgresTestConfig;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.time.Instant;
import java.time.Clock;
import java.time.ZoneOffset;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import(PostgresTestConfig.class)
class IdempotencyServiceTest {
    @Autowired IdempotencyService service;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired JsonMapper json;
    private String scope;

    @BeforeEach
    void setup() {
        scope = service.scope("user:" + UUID.randomUUID(), "POST", "/api/v1/probe");
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS idempotency_test_effects (
                    token text UNIQUE DEFERRABLE INITIALLY DEFERRED
                )
                """);
    }

    @Test
    void replaysOriginalStatusAndBodyWithOneEffect() {
        AtomicInteger calls = new AtomicInteger();
        var first = service.execute(scope, "key", Map.of("text", "hello"), Reply.class, () -> {
            calls.incrementAndGet();
            effect(scope);
            return new IdempotentResponse<>(201, new Reply("123", "hello"));
        });
        var replay = service.execute(scope, "key", Map.of("text", "hello"), Reply.class, () -> {
            throw new AssertionError("재요청은 실행하지 않아야 한다");
        });
        assertThat(replay).isEqualTo(first);
        assertThat(calls).hasValue(1);
        assertThat(effects(scope)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT response_body::text FROM idempotency_records WHERE scope = ?",
                String.class, scope)).contains("hello");
    }

    @Test
    void differentBodyCannotReuseKey() {
        execute(scope, "key", Map.of("text", "one"));
        assertCode(ErrorCode.IDEMPOTENCY_KEY_REUSED,
                () -> execute(scope, "key", Map.of("text", "two")));
    }

    @Test
    void decimalPrecisionIsPreservedWhenComparingBodies() {
        execute(scope, "key", Map.of("value", new BigDecimal("0.12345678901234567891")));
        assertCode(ErrorCode.IDEMPOTENCY_KEY_REUSED,
                () -> execute(scope, "key", Map.of("value", new BigDecimal("0.12345678901234567892"))));
    }

    @Test
    void objectFieldOrderDoesNotMatterButArrayOrderDoes() {
        var reversed = new LinkedHashMap<String, Object>();
        reversed.put("z", Map.of("second", 2, "first", 1));
        reversed.put("a", List.of("one", "two"));
        var first = execute(scope, "key", reversed);
        var replay = execute(scope, "key", Map.of("a", List.of("one", "two"),
                "z", Map.of("first", 1, "second", 2)));
        assertThat(replay).isEqualTo(first);
        assertCode(ErrorCode.IDEMPOTENCY_KEY_REUSED, () -> execute(scope, "key",
                Map.of("a", List.of("two", "one"), "z", Map.of("first", 1, "second", 2))));
    }

    @Test
    void actorMethodAndConcreteRouteAreIsolated() {
        String actor = UUID.randomUUID().toString();
        List<String> scopes = List.of(service.scope(actor, "POST", "/rooms/1/tasks"),
                service.scope(actor + "other", "POST", "/rooms/1/tasks"),
                service.scope(actor, "PUT", "/rooms/1/tasks"),
                service.scope(actor, "POST", "/rooms/2/tasks"));
        AtomicInteger calls = new AtomicInteger();
        for (String separate : scopes) {
            service.execute(separate, "same-key", null, Reply.class,
                    () -> new IdempotentResponse<>(201, new Reply("" + calls.incrementAndGet(), "ok")));
        }
        assertThat(calls).hasValue(4);
    }

    @Test
    void simultaneousRequestIsRejectedWithoutWaitingAndThenReplayed() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> service.execute(scope, "key", null, Reply.class, () -> {
                effect(scope);
                started.countDown();
                try {
                    if (!release.await(15, TimeUnit.SECONDS)) throw new AssertionError("해제 대기 시간 초과");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
                return new IdempotentResponse<>(201, new Reply("1", "saved"));
            }));
            try {
                assertThat(started.await(15, TimeUnit.SECONDS)).isTrue();
                var duplicate = pool.submit(() -> {
                    assertCode(ErrorCode.REQUEST_IN_PROGRESS, () -> execute(scope, "key", null));
                });
                duplicate.get(5, TimeUnit.SECONDS);
                // 예약 전 트랜잭션도 응답 저장도 아직 커밋되지 않았다.
                assertThat(effects(scope)).isZero();
                assertThat(records()).isZero();
            } finally {
                release.countDown();
            }
            var original = first.get(10, TimeUnit.SECONDS);
            assertThat(execute(scope, "key", null)).isEqualTo(original);
            assertThat(effects(scope)).isEqualTo(1);
        }
    }

    @Test
    void operationFailureRollsBackBothRecordAndEffectAndAllowsRetry() {
        assertThatThrownBy(() -> service.execute(scope, "key", null, Reply.class, () -> {
            effect(scope);
            throw new IllegalStateException("test failure");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(records()).isZero();
        assertThat(effects(scope)).isZero();
        execute(scope, "key", null);
        assertThat(records()).isEqualTo(1);
    }

    @Test
    void deferredCommitFailureDoesNotLeaveSuccessfulResponse() {
        assertThatThrownBy(() -> service.execute(scope, "key", null, Reply.class, () -> {
            effect(scope);
            effect(scope); // 중복 제약은 COMMIT 때 검사한다.
            return new IdempotentResponse<>(201, new Reply("1", "not committed"));
        })).isInstanceOf(RuntimeException.class);
        assertThat(records()).isZero();
        assertThat(effects(scope)).isZero();
        execute(scope, "key", null);
        assertThat(records()).isEqualTo(1);
    }

    @Test
    void participatesInCallerTransactionAndRollsBackWithIt() {
        assertThatThrownBy(() -> new TransactionTemplate(transactions).execute(ignored -> {
            service.execute(scope, "key", null, Reply.class, () -> {
                effect(scope);
                return new IdempotentResponse<>(201, new Reply("1", "saved"));
            });
            throw new IllegalStateException("caller failed");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(records()).isZero();
        assertThat(effects(scope)).isZero();
    }

    @Test
    void expiredKeyCanExecuteAgainWithoutTouchingOtherKeys() {
        execute(scope, "old", Map.of("v", 1));
        execute(scope, "keep", null);
        jdbc.update("""
                UPDATE idempotency_records SET created_at = now() - interval '48 hours',
                    expires_at = now() - interval '1 hour' WHERE scope = ? AND request_key = 'old'
                """, scope);
        var result = execute(scope, "old", Map.of("v", 2));
        assertThat(result.status()).isEqualTo(201);
        assertThat(records()).isEqualTo(2);
        assertThat(jdbc.queryForObject("""
                SELECT expires_at - created_at = interval '24 hours'
                FROM idempotency_records WHERE scope = ? AND request_key = 'old'
                """, Boolean.class, scope)).isTrue();
    }

    @Test
    void existingInProgressRecordIsConflict() {
        execute(scope, "key", null);
        jdbc.update("""
                UPDATE idempotency_records SET status = 'IN_PROGRESS', response_code = NULL,
                    response_body = NULL WHERE scope = ?
                """, scope);
        assertCode(ErrorCode.REQUEST_IN_PROGRESS, () -> execute(scope, "key", null));
    }

    @Test
    void emptyAndOversizedKeysAreRejectedBeforeExecution() {
        for (String key : new String[] {null, "", "  ", "x".repeat(101), "bad\nkey"}) {
            assertCode(ErrorCode.VALIDATION_ERROR, () -> execute(scope, key, null));
        }
        assertThat(records()).isZero();
        assertThat(execute(scope, "x".repeat(100), null).status()).isEqualTo(201);
    }

    @Test
    void noContentResponseCanBeReplayed() {
        var first = service.execute(scope, "key", null, Void.class, () -> new IdempotentResponse<>(204, null));
        var replay = service.execute(scope, "key", null, Void.class, () -> {
            throw new AssertionError("재실행 금지");
        });
        assertThat(replay).isEqualTo(first);
        assertThat(replay.body()).isNull();
    }

    @Test
    void exactExpiryBoundaryStartsNewRequest() {
        Instant start = Instant.parse("2026-12-14T00:00:00Z");
        var initial = new IdempotencyService(jdbc, json, Clock.fixed(start, ZoneOffset.UTC), transactions);
        initial.execute(scope, "key", null, Reply.class,
                () -> new IdempotentResponse<>(201, new Reply("first", "old")));
        var atExpiry = new IdempotencyService(jdbc, json,
                Clock.fixed(start.plusSeconds(86400), ZoneOffset.UTC), transactions);
        var next = atExpiry.execute(scope, "key", Map.of("new", true), Reply.class,
                () -> new IdempotentResponse<>(201, new Reply("second", "new")));
        assertThat(next.body().id()).isEqualTo("second");
        assertThat(records()).isEqualTo(1);
    }

    @Test
    void responseSerializationFailureRollsBackEffectAndRecord() {
        assertThatThrownBy(() -> service.execute(scope, "key", null, BrokenReply.class, () -> {
            effect(scope);
            return new IdempotentResponse<>(201, new BrokenReply());
        })).isInstanceOf(RuntimeException.class);
        assertThat(records()).isZero();
        assertThat(effects(scope)).isZero();
    }

    private IdempotentResponse<Reply> execute(String scope, String key, Object body) {
        return service.execute(scope, key, body, Reply.class,
                () -> new IdempotentResponse<>(201, new Reply(UUID.randomUUID().toString(), "saved")));
    }

    private void effect(String token) {
        jdbc.update("INSERT INTO idempotency_test_effects (token) VALUES (?)", token);
    }

    private int effects(String token) {
        return jdbc.queryForObject("SELECT count(*) FROM idempotency_test_effects WHERE token = ?", Integer.class, token);
    }

    private int records() {
        return jdbc.queryForObject("SELECT count(*) FROM idempotency_records WHERE scope = ?", Integer.class, scope);
    }

    private void assertCode(ErrorCode code, org.assertj.core.api.ThrowableAssert.ThrowingCallable operation) {
        assertThatThrownBy(operation).isInstanceOfSatisfying(ApiException.class,
                ex -> assertThat(ex.code()).isEqualTo(code));
    }

    public record Reply(String id, String text) { }

    public static class BrokenReply {
        public String getText() { throw new IllegalStateException("cannot serialize"); }
    }
}
