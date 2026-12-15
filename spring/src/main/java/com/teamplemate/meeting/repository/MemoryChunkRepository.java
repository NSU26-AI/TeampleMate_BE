/*
 * memory_chunks 저장소. 벡터 열(pgvector)과 거리 연산자(<=>)는 JPA가 다루지 못해 JdbcTemplate으로 직접 쓴다.
 *
 * 벡터는 '[0.1,0.2]' 문자열로 보내고 SQL에서 cast(... as vector)로 바꾼다.
 * 검색 SQL은 room_id 조건을 항상 포함한다(다른 방 청크가 나올 수 없게 하는 것은 이 저장소의 책임이다).
 */
package com.teamplemate.meeting.repository;

import com.teamplemate.meeting.dto.MemoryHit;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class MemoryChunkRepository {

    private final JdbcTemplate jdbc;

    public MemoryChunkRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 저장할 청크 한 건. */
    public record NewChunk(String sourceType, long sourceId, String text, float[] embedding) {
    }

    /** 한 회의의 청크를 모두 지운다. 재색인이 쓴다. */
    public void deleteByMeetingId(long meetingId) {
        jdbc.update("delete from memory_chunks where meeting_id = ?", meetingId);
    }

    public void insert(long roomId, long meetingId, int version, String embeddingModel, NewChunk chunk) {
        jdbc.update("insert into memory_chunks (room_id, meeting_id, source_type, source_id, text, version, "
                + "embedding_model, embedding) values (?, ?, ?, ?, ?, ?, ?, cast(? as vector))",
                roomId, meetingId, chunk.sourceType(), chunk.sourceId(), chunk.text(), version, embeddingModel,
                literal(chunk.embedding()));
    }

    /**
     * 질문 벡터와 코사인 거리가 가까운 순서로 청크를 찾는다.
     * 같은 방, 같은 임베딩 모델만 대상이다(모델이 다르면 벡터 공간이 달라 거리가 의미 없다).
     * 거리가 같으면 id 순으로 정해 결과가 매번 같게 한다.
     */
    public List<MemoryHit> search(long roomId, String embeddingModel, float[] query, int limit) {
        return jdbc.query("select source_type, source_id, meeting_id, text, version from memory_chunks "
                + "where room_id = ? and embedding_model = ? "
                + "order by embedding <=> cast(? as vector), id limit ?",
                (rs, row) -> new MemoryHit(rs.getString("source_type"), String.valueOf(rs.getLong("source_id")),
                        String.valueOf(rs.getLong("meeting_id")), rs.getString("text"), rs.getInt("version")),
                roomId, embeddingModel, literal(query), limit);
    }

    // pgvector 입력 형식 '[0.1,0.2]'. Float.toString은 지역 설정과 무관하게 점(.)을 쓴다
    private static String literal(float[] vector) {
        StringBuilder text = new StringBuilder("[");
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                text.append(',');
            }
            text.append(vector[i]);
        }
        return text.append(']').toString();
    }
}
