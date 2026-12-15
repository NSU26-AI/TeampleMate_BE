package com.teamplemate.timetable.entity;

import com.teamplemate.shared.entity.BaseEntity;
import jakarta.persistence.*;
import java.time.Instant;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "timetables")
public class Timetable extends BaseEntity {
    public enum State { DRAFT, CONFIRMED, ARCHIVED }
    @Column(name = "user_id", nullable = false) private long userId;
    @Column(name = "source_file_id") private Long sourceFileId;
    @Column(nullable = false) private int version;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20) private State state;
    @JdbcTypeCode(SqlTypes.JSON) @Column(name = "parsed_result", columnDefinition = "jsonb") private String parsedResult;
    @Column(name = "confirmed_at") private Instant confirmedAt;

    protected Timetable() { }
    public static Timetable draft(long userId, long fileId, int version) {
        var timetable = new Timetable();
        timetable.userId = userId;
        timetable.sourceFileId = fileId;
        timetable.version = version;
        timetable.state = State.DRAFT;
        timetable.parsedResult = "{\"events\":[]}";
        return timetable;
    }
    public Long sourceFileId() { return sourceFileId; }
    public int version() { return version; }
    public State state() { return state; }
    public void archive() {
        if (state != State.CONFIRMED) throw new IllegalStateException("확정본만 보관할 수 있습니다.");
        state = State.ARCHIVED;
    }
    public void confirm(int nextVersion, Instant at) {
        if (state != State.DRAFT || nextVersion <= version) throw new IllegalStateException("초안만 확정할 수 있습니다.");
        version = nextVersion;
        state = State.CONFIRMED;
        confirmedAt = at;
    }
    public Timetable revision(int nextVersion, Instant at) {
        if (state != State.CONFIRMED || nextVersion <= version) throw new IllegalStateException("확정본만 수정할 수 있습니다.");
        var revision = new Timetable();
        revision.userId = userId;
        revision.sourceFileId = sourceFileId;
        revision.parsedResult = parsedResult;
        revision.version = nextVersion;
        revision.state = State.CONFIRMED;
        revision.confirmedAt = at;
        return revision;
    }
    public void storeDraft(String json) {
        if (state != State.DRAFT) throw new IllegalStateException("초안만 변경할 수 있습니다.");
        parsedResult = json;
    }
}
