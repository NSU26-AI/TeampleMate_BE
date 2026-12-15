/*
 * 회의 안건(ERD meeting_agenda_items). 자동 생성된 안건과 손으로 넣은 안건이 같은 표에 있다.
 * 누가 쓰나: meeting 도메인의 service.
 */
package com.teamplemate.meeting.entity;

import com.teamplemate.shared.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;

@Entity
@Table(name = "meeting_agenda_items")
public class MeetingAgendaItem extends BaseEntity {

    @Column(nullable = false, updatable = false)
    private long meetingId;

    @Column(nullable = false, columnDefinition = "text")
    private String text;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false, length = 30)
    private AgendaSourceKind sourceKind;

    /** 종류별 원천 ID(결정, 할 일 등). 없으면 null. 존재 검증은 서비스가 한다. */
    @Column(updatable = false)
    private Long sourceId;

    @Column(nullable = false)
    private int position;

    protected MeetingAgendaItem() {
    }

    public static MeetingAgendaItem of(long meetingId, String text, AgendaSourceKind sourceKind, Long sourceId,
            int position) {
        MeetingAgendaItem item = new MeetingAgendaItem();
        item.meetingId = meetingId;
        item.text = text;
        item.sourceKind = sourceKind;
        item.sourceId = sourceId;
        item.position = position;
        return item;
    }

    public long getMeetingId() {
        return meetingId;
    }

    public String getText() {
        return text;
    }

    public AgendaSourceKind getSourceKind() {
        return sourceKind;
    }

    public Long getSourceId() {
        return sourceId;
    }

    public int getPosition() {
        return position;
    }
}
