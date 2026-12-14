/* 고충 저장소. complaint 도메인의 서비스만 쓴다. */
package com.teamplemate.complaint.repository;

import com.teamplemate.complaint.entity.Complaint;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ComplaintRepository extends JpaRepository<Complaint, Long> {

    /** 이 방에서 한 제보자의 고충을 최신순으로 읽는다. */
    List<Complaint> findByRoomIdAndReporterMemberIdOrderByCreatedAtDescIdDesc(long roomId, long reporterMemberId);
}
