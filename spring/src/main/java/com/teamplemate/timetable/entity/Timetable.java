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
    public void storeDraft(String json) {
        if (state != State.DRAFT) throw new IllegalStateException("초안만 변경할 수 있습니다.");
        parsedResult = json;
    }
}
