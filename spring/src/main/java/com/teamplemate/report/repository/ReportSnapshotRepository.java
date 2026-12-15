/*
 * 기여 리포트 버전 저장소. report 도메인 서비스만 쓴다.
 */
package com.teamplemate.report.repository;

import com.teamplemate.report.entity.ReportSnapshot;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ReportSnapshotRepository extends JpaRepository<ReportSnapshot, Long> {

    /** URL의 roomId와 리포트의 room_id가 같을 때만 찾는다(다르면 404 처리). */
    Optional<ReportSnapshot> findByRoomIdAndId(long roomId, long id);

    /** 방의 가장 최신 버전. 다음 version 계산과 현재 리포트 조회에 쓴다. */
    Optional<ReportSnapshot> findTopByRoomIdOrderByVersionDesc(long roomId);

    /**
     * 확인·PDF 생성처럼 경합하는 곳에서 행을 잠그고 읽는다(SELECT ... FOR UPDATE).
     * 반드시 트랜잭션 안에서 부른다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from ReportSnapshot r where r.roomId = :roomId and r.id = :id")
    Optional<ReportSnapshot> findForUpdate(@Param("roomId") long roomId, @Param("id") long id);

    /**
     * 방의 최신 버전을 잠그고 읽는다(SELECT ... FOR UPDATE, 가장 큰 version 한 행). 새 버전을 만들 때 쓴다.
     * 반드시 트랜잭션 안에서 부른다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from ReportSnapshot r where r.roomId = :roomId and r.version = "
            + "(select max(x.version) from ReportSnapshot x where x.roomId = :roomId)")
    Optional<ReportSnapshot> findLatestForUpdate(@Param("roomId") long roomId);
}
