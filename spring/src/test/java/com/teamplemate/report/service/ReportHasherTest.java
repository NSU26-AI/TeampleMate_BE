/*
 * 리포트 스냅샷 해시 단위 테스트. 같은 내용이면 키 순서와 상관없이 같은 해시, 값이 바뀌면 다른 해시여야
 * 확인 시점의 내용이 바뀌지 않았음을 증명할 수 있다.
 */
package com.teamplemate.report.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ReportHasherTest {

    private final ReportHasher hasher = new ReportHasher();

    private static Map<String, Object> snapshot() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("courseName", "소프트웨어공학");
        m.put("period", Map.of("from", "2026-12-01", "to", "2026-12-14"));
        m.put("members", List.of(Map.of("memberId", "1", "initialTaskIds", List.of("100", "200"))));
        return m;
    }

    @Test
    @DisplayName("같은 입력은 항상 같은 해시를 낸다")
    void sameInputSameHash() {
        assertThat(hasher.hash(snapshot())).isEqualTo(hasher.hash(snapshot()));
    }

    @Test
    @DisplayName("키를 넣은 순서가 달라도 해시는 같다(키 정렬 JSON)")
    void keyOrderDoesNotChangeHash() {
        Map<String, Object> reversed = new LinkedHashMap<>();
        Map<String, Object> original = snapshot();
        List<String> keys = original.keySet().stream().toList();
        for (int i = keys.size() - 1; i >= 0; i--) {
            reversed.put(keys.get(i), original.get(keys.get(i)));
        }

        assertThat(hasher.hash(reversed)).isEqualTo(hasher.hash(original));
    }

    @Test
    @DisplayName("값이 하나라도 바뀌면 해시가 달라진다")
    void anyValueChangeChangesHash() {
        Map<String, Object> changed = snapshot();
        changed.put("courseName", "소프트웨어공학 ");

        assertThat(hasher.hash(changed)).isNotEqualTo(hasher.hash(snapshot()));

        // 중첩 값 변경도 잡아낸다
        Map<String, Object> nested = snapshot();
        nested.put("members", List.of(Map.of("memberId", "1", "initialTaskIds", List.of("100", "201"))));
        assertThat(hasher.hash(nested)).isNotEqualTo(hasher.hash(snapshot()));
    }

    @Test
    @DisplayName("해시는 SHA-256 소문자 hex 64자다")
    void lengthIs64() {
        assertThat(hasher.hash(snapshot())).hasSize(64).matches("[0-9a-f]{64}");
    }
}
