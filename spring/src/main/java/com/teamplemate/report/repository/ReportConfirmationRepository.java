/*
 * 팀원별 리포트 확인 저장소. report 도메인 서비스만 쓴다.
 */
package com.teamplemate.report.repository;

import com.teamplemate.report.entity.ReportConfirmation;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface ReportConfirmationRepository extends JpaRepository<ReportConfirmation, Long> {

    /** 한 리포트의 모든 팀원 확인 행. 전원 확인 여부 판단에 쓴다. */
    List<ReportConfirmation> findByReportId(long reportId);
}
