/*
 * 문장을 임베딩 벡터로 바꾸는 AI 서버 호출의 포트(A096 회의 기억 검색의 색인과 질의가 쓴다).
 *
 * 구현: HttpEmbeddingClient(AI 서버 POST /internal/v1/embeddings). 테스트는 Fake를 쓴다.
 * 임베딩 모델은 AI 서버 설정(EMBEDDING_MODEL)이 정하고, 응답이 모델 이름을 함께 알려 준다.
 */
package com.teamplemate.meeting.port;

import java.util.List;

public interface EmbeddingClient {

    /**
     * @param texts 벡터로 바꿀 문장들(비어 있지 않은 문장)
     * @return 모델 이름과, 입력과 같은 순서·같은 개수의 벡터
     * @throws com.teamplemate.shared.error.ApiException DEPENDENCY_UNAVAILABLE: AI 서버 장애, 모델 미설정(503),
     *                                                   계약에 어긋난 응답
     */
    Embeddings embed(List<String> texts);
}
