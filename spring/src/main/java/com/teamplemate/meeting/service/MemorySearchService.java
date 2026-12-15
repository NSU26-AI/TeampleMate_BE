/*
 * 회의 기억 검색 유스케이스(A096 search_memory).
 *
 * 누가 부르나: MemorySearchToolController. 무엇을 부르나: EmbeddingClient(질문 임베딩), MemoryChunkRepository.
 * 질문을 임베딩한 뒤, 같은 방·같은 임베딩 모델의 청크 중 가까운 순서로 limit건을 돌려준다.
 * 방 필터는 저장소 SQL이 항상 건다. 임베딩 서버 장애는 DEPENDENCY_UNAVAILABLE로 알리고 빈 결과로 숨기지 않는다
 * (에이전트가 "기억이 없다"고 잘못 판단하지 않게).
 * 트랜잭션을 열지 않는다: 외부 AI 호출 동안 DB 연결을 잡고 있지 않기 위해서다(조회 한 번이라 일관성 문제도 없다).
 */
package com.teamplemate.meeting.service;

import com.teamplemate.meeting.dto.MemoryHit;
import com.teamplemate.meeting.port.EmbeddingClient;
import com.teamplemate.meeting.port.Embeddings;
import com.teamplemate.meeting.repository.MemoryChunkRepository;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import java.util.List;
import org.springframework.stereotype.Service;

@Service
public class MemorySearchService {

    private final EmbeddingClient embeddingClient;
    private final MemoryChunkRepository chunks;

    public MemorySearchService(EmbeddingClient embeddingClient, MemoryChunkRepository chunks) {
        this.embeddingClient = embeddingClient;
        this.chunks = chunks;
    }

    /**
     * @param roomId 검색할 방. 이 방의 청크만 나온다
     * @param query  질문 문장
     * @param limit  최대 건수(1~10은 요청 검증이 보장한다)
     * @throws ApiException DEPENDENCY_UNAVAILABLE: 임베딩 서버 장애
     */
    public List<MemoryHit> search(long roomId, String query, int limit) {
        Embeddings embedded = embeddingClient.embed(List.of(query));
        // 클라이언트 구현이 개수를 보장하지만, 어긋나면 잘못된 벡터로 검색하지 않고 장애로 본다
        if (embedded.vectors().size() != 1) {
            throw new ApiException(ErrorCode.DEPENDENCY_UNAVAILABLE);
        }
        return chunks.search(roomId, embedded.model(), embedded.vectors().get(0), limit);
    }
}
