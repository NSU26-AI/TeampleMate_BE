package com.teamplemate.assignment.repository;

import com.teamplemate.assignment.entity.RubricItem;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RubricItemRepository extends JpaRepository<RubricItem, Long> {
    List<RubricItem> findByAssignmentIdOrderByPositionAscIdAsc(long assignmentId);
    void deleteByAssignmentId(long assignmentId);
}
