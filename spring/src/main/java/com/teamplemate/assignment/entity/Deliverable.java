package com.teamplemate.assignment.entity;

import com.teamplemate.shared.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

@Entity
@Table(name = "deliverables")
public class Deliverable extends BaseEntity {
    @Column(name = "assignment_id", nullable = false, updatable = false)
    private long assignmentId;
    @Column(nullable = false, length = 200)
    private String title;
    @Column(columnDefinition = "text")
    private String description;
    @Column(nullable = false)
    private int position;
    protected Deliverable() { }
    public static Deliverable create(long assignmentId, String title, String description, int position) {
        Deliverable item = new Deliverable(); item.assignmentId = assignmentId; item.title = title;
        item.description = description; item.position = position; return item;
    }
    public long assignmentId() { return assignmentId; }
    public String title() { return title; }
    public String description() { return description; }
    public int position() { return position; }
}
