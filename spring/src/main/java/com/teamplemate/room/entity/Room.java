package com.teamplemate.room.entity;

import com.teamplemate.shared.entity.BaseEntity;
import com.teamplemate.shared.error.ApiException;
import com.teamplemate.shared.error.ErrorCode;
import jakarta.persistence.*;
import java.time.Instant;
import java.time.LocalTime;
import org.hibernate.annotations.JdbcType;
import org.hibernate.type.descriptor.jdbc.LocalTimeJdbcType;

@Entity
@Table(name = "rooms")
public class Room extends BaseEntity {
    public enum Phase { PLANNING, SCHEDULING, MEETING_SCHEDULED, PROCESSING, IN_PROGRESS, REVIEW, WRAP_UP, CLOSED }

    @Column(nullable = false, length = 100) private String name;
    @Column(name = "owner_member_id") private Long ownerMemberId;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 30) private Phase phase;
    @Column(name = "deadline_at", nullable = false) private Instant deadlineAt;
    @Column(nullable = false, length = 50) private String timezone;
    @JdbcType(LocalTimeJdbcType.class)
    @Column(name = "complaint_batch_time", nullable = false) private LocalTime complaintBatchTime;
    @Column(name = "is_demo", nullable = false) private boolean demo;
    @Column(name = "demo_clock_at") private Instant demoClockAt;
    @Version @Column(nullable = false) private int version;
    @Column(name = "plan_recalc_required", nullable = false) private boolean planRecalcRequired;

    protected Room() { }

    public static Room create(String name, Instant deadlineAt, String timezone) {
        Room room = new Room();
        room.name = name;
        room.deadlineAt = deadlineAt;
        room.timezone = timezone;
        room.phase = Phase.PLANNING;
        room.complaintBatchTime = LocalTime.of(21, 0);
        room.version = 1;
        return room;
    }

    public void enableDemo() {
        this.demo = true;
    }

    public void transitionTo(Phase target) {
        if (target == null || phase == Phase.CLOSED || target.ordinal() != phase.ordinal() + 1) {
            throw new ApiException(ErrorCode.INVALID_STATE);
        }
        phase = target;
    }

    public String name() { return name; }
    public Instant deadlineAt() { return deadlineAt; }
    public String timezone() { return timezone; }
    public Phase phase() { return phase; }
    public int version() { return version; }
    public LocalTime complaintBatchTime() { return complaintBatchTime; }
    public boolean isDemo() { return demo; }
    public boolean planRecalcRequired() { return planRecalcRequired; }
    public void updateSettings(String name, Instant deadlineAt, LocalTime complaintBatchTime) {
        if (name != null) this.name = name;
        if (deadlineAt != null && !this.deadlineAt.equals(deadlineAt)) {
            this.deadlineAt = deadlineAt;
            planRecalcRequired = true;
        }
        if (complaintBatchTime != null) this.complaintBatchTime = complaintBatchTime;
    }
}
