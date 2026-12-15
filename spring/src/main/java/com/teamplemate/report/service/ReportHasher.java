/*
 * 리포트 스냅샷 해시 정책(순수 Java, 스프링 의존 없음).
 *
 * 팀원이 "확인"을 누른 시점의 스냅샷 내용이 이후에 바뀌지 않았음을 증명하려고, 스냅샷을
 * 키 정렬된 JSON으로 만든 뒤 SHA-256 소문자 hex(64자)로 요약한다.
 * 같은 내용이면 Map에 키를 넣은 순서와 상관없이 항상 같은 해시가 나와야 하므로,
 * 직렬화 전에 모든 Map을 키 순서(TreeMap)로 다시 담는다. 목록은 순서가 의미이므로 그대로 둔다.
 * 해시 입력에 넣을 설명 문구를 걸러내는 일은 호출자의 책임이다(여기서는 받은 그대로 계산한다).
 */
package com.teamplemate.report.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import tools.jackson.databind.json.JsonMapper;

public class ReportHasher {

    /** 프로젝트가 이미 쓰는 Jackson(tools.jackson) 기본 매퍼. 정렬은 canonicalize가 보장한다. */
    private final JsonMapper json = JsonMapper.builder().build();

    public String hash(Map<String, Object> canonicalSnapshot) {
        String text = json.writeValueAsString(canonicalize(canonicalSnapshot));
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest); // 소문자 hex 64자
        } catch (NoSuchAlgorithmException e) {
            // SHA-256은 모든 JVM이 제공해야 하는 알고리즘이라 실제로는 발생하지 않는다
            throw new IllegalStateException("SHA-256을 사용할 수 없습니다", e);
        }
    }

    /** Map은 키 정렬 TreeMap으로, 목록은 원소를 재귀 변환해 순서를 유지한다. 그 외 값은 그대로 둔다. */
    private static Object canonicalize(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                sorted.put(String.valueOf(e.getKey()), canonicalize(e.getValue()));
            }
            return sorted;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            for (Object item : list) {
                copy.add(canonicalize(item));
            }
            return copy;
        }
        return value;
    }
}
