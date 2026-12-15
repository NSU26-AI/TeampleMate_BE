/*
 * 전사 발언과 시간 근거(ERD utterances). (meeting_id, sequence)는 DB가 유일하게 지킨다.
 * 누가 쓰나: meeting 도메인의 service. 한 번 만들면 바꾸지 않는다.
 */
package com.teamplemate.meeting.entity;

import com.teamplemate.shared.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

@Entity
@Table(name = "utterances")
public class Utterance extends BaseEntity {

    @Column(nullable = false, updatable = false)
    private long meetingId;

    @Column(nullable = false, updatable = false)
    private long speakerId;

    /** 녹음 기준 시작·끝(밀리초). */
    @Column(nullable = false, updatable = false)
    private int startMs;

    @Column(nullable = false, updatable = false)
    private int endMs;

    @Column(nullable = false, updatable = false, columnDefinition = "text")
    private String text;

    /** 회의 안에서의 정렬 순번. */
    @Column(nullable = false, updatable = false)
    private int sequence;

    protected Utterance() {
    }

    public static Utterance of(long meetingId, long speakerId, int startMs, int endMs, String text, int sequence) {
        Utterance utterance = new Utterance();
        utterance.meetingId = meetingId;
        utterance.speakerId = speakerId;
        utterance.startMs = startMs;
        utterance.endMs = endMs;
        utterance.text = text;
        utterance.sequence = sequence;
        return utterance;
    }

    public long getMeetingId() {
        return meetingId;
    }

    public long getSpeakerId() {
        return speakerId;
    }

    public int getStartMs() {
        return startMs;
    }

    public int getEndMs() {
        return endMs;
    }

    public String getText() {
        return text;
    }

    public int getSequence() {
        return sequence;
    }
}
