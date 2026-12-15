package com.teamplemate.assignment.entity;

import com.teamplemate.shared.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.List;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "assignments")
public class Assignment extends BaseEntity {
    @Column(nullable = false, unique = true, updatable = false)
    private long roomId;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "source_file_ids", columnDefinition = "jsonb")
    private List<Long> sourceFileIds;

    @Column(name = "source_text", columnDefinition = "text")
    private String sourceText;

    @Column(length = 200)
    private String title;

    @Column(columnDefinition = "text")
    private String goal;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private AssignmentState state;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "parsed_result", columnDefinition = "jsonb")
    private String parsedResult;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "confirmed_result", columnDefinition = "jsonb")
    private String confirmedResult;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "readiness_result", columnDefinition = "jsonb")
    private String readinessResult;

    @Version
    @Column(nullable = false)
    private int version;

    @Column(name = "plan_state", nullable = false, length = 20)
    private String planState = "NOT_GENERATED";

    @Column(name = "plan_version", nullable = false)
    private int planVersion = 1;

    @Column(name = "confirmed_at")
    private Instant confirmedAt;

    protected Assignment() { }

    public static Assignment draft(long roomId, List<Long> sourceFileIds, String sourceText) {
        Assignment assignment = new Assignment();
        assignment.roomId = roomId;
        assignment.sourceFileIds = sourceFileIds == null ? null : List.copyOf(sourceFileIds);
        assignment.sourceText = sourceText;
        assignment.state = AssignmentState.DRAFT;
        assignment.version = 1;
        return assignment;
    }

    public void replaceSources(List<Long> sourceFileIds, String sourceText) {
        this.sourceFileIds = sourceFileIds == null ? null : List.copyOf(sourceFileIds);
        this.sourceText = sourceText;
        this.parsedResult = null;
        this.confirmedResult = null;
        this.title = null;
        this.goal = null;
    }

    public void storeParsedResult(String parsedResult) {
        this.parsedResult = parsedResult;
    }

    public void confirm(String title, String goal, String confirmedResult, Instant at) {
        this.title = title;
        this.goal = goal;
        this.confirmedResult = confirmedResult;
        this.state = AssignmentState.CONFIRMED;
        this.confirmedAt = at;
    }

    public void storeReadiness(String readinessResult) {
        this.readinessResult = readinessResult;
    }

    public long roomId() { return roomId; }
    public List<Long> sourceFileIds() { return sourceFileIds == null ? List.of() : List.copyOf(sourceFileIds); }
    public String sourceText() { return sourceText; }
    public String title() { return title; }
    public String goal() { return goal; }
    public AssignmentState state() { return state; }
    public String parsedResult() { return parsedResult; }
    public String confirmedResult() { return confirmedResult; }
    public String readinessResult() { return readinessResult; }
    public int version() { return version; }
    public Instant confirmedAt() { return confirmedAt; }
}
