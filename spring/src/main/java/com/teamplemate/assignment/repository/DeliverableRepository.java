package com.teamplemate.assignment.repository;

import com.teamplemate.assignment.entity.Deliverable;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface DeliverableRepository extends JpaRepository<Deliverable, Long> {
    List<Deliverable> findByAssignmentIdOrderByPositionAscIdAsc(long assignmentId);
    void deleteByAssignmentId(long assignmentId);
}
