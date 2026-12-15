/*
 * 화자 분리 결과와 팀원 매핑(ERD meeting_speakers). (meeting_id, speaker_key)는 DB가 유일하게 지킨다.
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
@Table(name = "meeting_speakers")
public class MeetingSpeaker extends BaseEntity {

    @Column(nullable = false, updatable = false)
    private long meetingId;

    @Column(nullable = false, updatable = false, length = 50)
    private String speakerKey;

    /** 누구인지 모르면 null이다. */
    private Long memberId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private SpeakerMappingSource mappingSource;

    protected MeetingSpeaker() {
    }

    /** 전사 직후의 화자. 아직 팀원과 연결되지 않았다. */
    public static MeetingSpeaker unmapped(long meetingId, String speakerKey) {
        MeetingSpeaker speaker = new MeetingSpeaker();
        speaker.meetingId = meetingId;
        speaker.speakerKey = speakerKey;
        speaker.mappingSource = SpeakerMappingSource.UNMAPPED;
        return speaker;
    }

    /** 화자를 팀원에게 연결한다. 출처(AI 추정 또는 수동)를 함께 남긴다. */
    public void mapTo(long memberId, SpeakerMappingSource source) {
        this.memberId = memberId;
        this.mappingSource = source;
    }

    /** 팀원 연결을 풀고 UNMAPPED로 되돌린다(A053에서 memberId를 null로 보낸 경우). */
    public void unmap() {
        this.memberId = null;
        this.mappingSource = SpeakerMappingSource.UNMAPPED;
    }

    public long getMeetingId() {
        return meetingId;
    }

    public String getSpeakerKey() {
        return speakerKey;
    }

    public Long getMemberId() {
        return memberId;
    }

    public SpeakerMappingSource getMappingSource() {
        return mappingSource;
    }
}
