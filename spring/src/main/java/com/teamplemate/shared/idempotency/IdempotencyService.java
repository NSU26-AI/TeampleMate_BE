package com.teamplemate.shared.idempotency;

import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * 인증·권한 확인 후 호출한다. scope는 서버가 확인한 actor + method + 실제 route로 만든다.
 * 콜백의 DB 변경과 성공 응답 저장이 함께 커밋된다. 예외는 기록과 변경을 함께 롤백한다.
 * 외부 HTTP 호출 등 트랜잭션으로 되돌릴 수 없는 효과는 콜백에 넣지 않는다.
 */
@Service
public class IdempotencyService {
    private static final Duration RETENTION = Duration.ofHours(24);

    private final JdbcTemplate jdbc;
    private final JsonMapper json;
    private final JsonMapper requestJson;
    private final Clock clock;
    private final TransactionTemplate transaction;

    public IdempotencyService(JdbcTemplate jdbc, JsonMapper json, Clock clock,
            PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.json = json;
        // 정규화 중 BigDecimal을 double로 바꾸면 서로 다른 본문이 같은 해시가 될 수 있다.
        this.requestJson = json.rebuild().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
        this.clock = clock;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    /**
     * responseType은 엔티티가 아닌 응답 DTO의 타입이다. 목록은 Page DTO 등으로 감싼다.
     * 모든 재요청도 이 메서드에 오기 전에 현재 권한을 확인해야 한다.
     */
    public <T> IdempotentResponse<T> execute(String scope, String key, Object requestBody,
            Class<T> responseType, Supplier<IdempotentResponse<T>> operation) {
        validate(scope, 200);
        validate(key, 100);
        // Map 키 순서와 JSON 공백은 본문의 의미를 바꾸지 않는다. 배열 순서는 유지한다.
        String requestHash = HexFormat.of().formatHex(digest(requestJson.writeValueAsBytes(
                canonical(requestJson.convertValue(requestBody, Object.class)))));
        long lockId = ByteBuffer.wrap(digest(json.writeValueAsBytes(List.of(scope, key)))).getLong();

        return transaction.execute(ignored -> {
            // 트랜잭션 잠금은 커밋/롤백/연결 종료 시 해제된다. 프로세스 중단으로 키가 영구 예약되지 않는다.
            if (!Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT pg_try_advisory_xact_lock(?)", Boolean.class, lockId))) {
                throw new ApiException(ErrorCode.REQUEST_IN_PROGRESS);
            }

            Instant now = clock.instant();
            List<StoredResponse> records = jdbc.query("""
                    SELECT request_hash, status, response_code, response_body::text, expires_at
                    FROM idempotency_records WHERE scope = ? AND request_key = ?
                    """, (rs, row) -> new StoredResponse(rs.getString(1), rs.getString(2), rs.getInt(3),
                    rs.getString(4), rs.getTimestamp(5).toInstant()), scope, key);
            if (!records.isEmpty() && records.getFirst().expiresAt().isAfter(now)) {
                StoredResponse stored = records.getFirst();
                if (!stored.hash().equals(requestHash)) {
                    throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_REUSED);
                }
                if (!stored.status().equals("COMPLETED")) {
                    throw new ApiException(ErrorCode.REQUEST_IN_PROGRESS);
                }
                return new IdempotentResponse<>(stored.code(), json.readValue(stored.body(), responseType));
            }

            // 같은 키의 만료 기록만 잠금 안에서 교체한다. 다른 키나 업무 데이터는 지우지 않는다.
            jdbc.update("DELETE FROM idempotency_records WHERE scope = ? AND request_key = ?", scope, key);
            jdbc.update("""
                    INSERT INTO idempotency_records
                        (scope, request_key, request_hash, status, expires_at, created_at, updated_at)
                    VALUES (?, ?, ?, 'IN_PROGRESS', ?, ?, ?)
                    """, scope, key, requestHash, Timestamp.from(now.plus(RETENTION)),
                    Timestamp.from(now), Timestamp.from(now));

            IdempotentResponse<T> response = operation.get();
            String body = json.writeValueAsString(response.body());
            jdbc.update("""
                    UPDATE idempotency_records
                    SET status = 'COMPLETED', response_code = ?, response_body = CAST(? AS jsonb), updated_at = ?
                    WHERE scope = ? AND request_key = ?
                    """, response.status(), body, Timestamp.from(clock.instant()), scope, key);
            return response;
        });
    }

    /** actor·경로 원문을 저장하지 않으면서 길이 제한 안에서 고정된 scope를 만든다. */
    public String scope(String actor, String method, String route) {
        if (actor == null || actor.isBlank() || method == null || method.isBlank()
                || route == null || !route.startsWith("/")) {
            throw new IllegalArgumentException("서버가 확인한 actor, method, route가 필요합니다.");
        }
        return HexFormat.of().formatHex(digest(json.writeValueAsBytes(List.of(actor, method, route))));
    }

    private static void validate(String value, int maxLength) {
        if (value == null || value.isBlank() || value.codePointCount(0, value.length()) > maxLength
                || value.codePoints().anyMatch(Character::isISOControl)) {
            throw new ApiException(ErrorCode.VALIDATION_ERROR);
        }
    }

    private static Object canonical(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            map.forEach((key, item) -> sorted.put((String) key, canonical(item)));
            return sorted;
        }
        if (value instanceof List<?> list) {
            return list.stream().map(IdempotencyService::canonical).toList();
        }
        return value;
    }

    private static byte[] digest(byte[] value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256을 사용할 수 없습니다.", e);
        }
    }

    private record StoredResponse(String hash, String status, int code, String body, Instant expiresAt) { }
}
