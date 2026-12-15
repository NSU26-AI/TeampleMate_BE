package com.teamplemate.assignment.entity;

import com.teamplemate.shared.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.time.LocalDate;

@Entity
@Table(name = "milestones")
public class Milestone extends BaseEntity {
    @Column(name = "room_id", nullable = false, updatable = false) private long roomId;
    @Column(name = "assignment_id", updatable = false) private Long assignmentId;
    @Column(nullable = false, length = 200) private String title;
    @Column(name = "starts_on", nullable = false) private LocalDate startsOn;
    @Column(name = "due_on", nullable = false) private LocalDate dueOn;
    @Column(name = "fixed_deadline", nullable = false) private boolean fixedDeadline;
    @Column(nullable = false) private int position;
    protected Milestone() { }
    public static Milestone fixed(long roomId, long assignmentId, String title, LocalDate startsOn, LocalDate dueOn, int position) {
        Milestone item = new Milestone(); item.roomId = roomId; item.assignmentId = assignmentId; item.title = title;
        item.startsOn = startsOn; item.dueOn = dueOn; item.fixedDeadline = true; item.position = position; return item;
    }
}
