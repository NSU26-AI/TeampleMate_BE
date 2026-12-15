/*
 * 테스트용 EmbeddingClient. AI 서버를 부르지 않고 결정적인 4차원 벡터를 돌려준다.
 *
 * 벡터 규칙: 문장에 미리 등록한 벡터(register)가 있으면 그것을, 없으면 글자 수를 4로 나눈 나머지 자리만 1인
 * 원-핫 벡터를 쓴다. 그래서 같은 문장은 항상 같은 벡터이고, 유사도 순서를 테스트가 손으로 정할 수 있다.
 * 실패를 흉내 내거나(fail), 모델 이름을 바꿔(setModel) 다른 임베딩 모델의 청크를 만들 수도 있다.
 * 받은 요청 문장은 기록한다.
 */
package com.teamplemate.meeting.port;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

public final class FakeEmbeddingClient implements EmbeddingClient {

    public static final String DEFAULT_MODEL = "fake-embed-1";

    private final Map<String, float[]> registered = new ConcurrentHashMap<>();
    public final List<List<String>> requests = new CopyOnWriteArrayList<>();
    private volatile String model = DEFAULT_MODEL;
    private volatile RuntimeException failure;

    /** 테스트 사이에 상태가 새지 않게 처음 값으로 되돌린다. */
    public void clear() {
        registered.clear();
        requests.clear();
        model = DEFAULT_MODEL;
        failure = null;
    }

    public void register(String text, float... vector) {
        registered.put(text, vector);
    }

    public void setModel(String value) {
        model = value;
    }

    public void fail(RuntimeException e) {
        failure = e;
    }

    @Override
    public Embeddings embed(List<String> texts) {
        requests.add(List.copyOf(texts));
        if (failure != null) {
            throw failure;
        }
        List<float[]> vectors = new ArrayList<>();
        for (String text : texts) {
            vectors.add(registered.getOrDefault(text, oneHot(text)));
        }
        return new Embeddings(model, vectors);
    }

    private static float[] oneHot(String text) {
        float[] vector = new float[4];
        vector[text.length() % 4] = 1f;
        return vector;
    }
}
