/*
 * 임베딩 결과. 모델 이름과 문장별 벡터다. vectors[i]는 입력 texts[i]의 벡터다.
 */
package com.teamplemate.meeting.port;

import java.util.List;

public record Embeddings(String model, List<float[]> vectors) {
}
