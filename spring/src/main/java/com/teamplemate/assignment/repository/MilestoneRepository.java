package com.teamplemate.assignment.repository;

import com.teamplemate.assignment.entity.Milestone;
import org.springframework.data.jpa.repository.JpaRepository;

public interface MilestoneRepository extends JpaRepository<Milestone, Long> {
    void deleteByAssignmentId(long assignmentId);
}
