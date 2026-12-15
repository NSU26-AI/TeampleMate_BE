package com.teamplemate.assignment.entity;

import com.teamplemate.shared.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.math.BigDecimal;

@Entity
@Table(name = "rubric_items")
public class RubricItem extends BaseEntity {
    @Column(name = "assignment_id", nullable = false, updatable = false)
    private long assignmentId;
    @Column(nullable = false, length = 200)
    private String title;
    @Column(precision = 7, scale = 2)
    private BigDecimal points;
    @Column(columnDefinition = "text")
    private String criteria;
    @Column(nullable = false)
    private int position;
    protected RubricItem() { }
    public static RubricItem create(long assignmentId, String title, BigDecimal points, String criteria, int position) {
        RubricItem item = new RubricItem(); item.assignmentId = assignmentId; item.title = title;
        item.points = points; item.criteria = criteria; item.position = position; return item;
    }
    public long assignmentId() { return assignmentId; }
    public String title() { return title; }
    public BigDecimal points() { return points; }
    public String criteria() { return criteria; }
    public int position() { return position; }
}
