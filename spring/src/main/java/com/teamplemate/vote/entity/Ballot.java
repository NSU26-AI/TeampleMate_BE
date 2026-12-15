/* 한 사람의 표(ERD ballots). 마감 전에는 선택을 바꿀 수 있고 마지막 것만 남는다. */
package com.teamplemate.vote.entity;

import com.teamplemate.shared.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.time.Instant;

@Entity
@Table(name = "ballots")
public class Ballot extends BaseEntity {

    @Column(nullable = false, updatable = false)
    private long voteId;

    @Column(nullable = false, updatable = false)
    private long memberId;

    @Column(nullable = false)
    private long optionId;

    @Column(nullable = false)
    private Instant castAt;

    /** JPA가 DB에서 읽을 때만 쓴다. */
    protected Ballot() {
    }

    public static Ballot cast(long voteId, long memberId, long optionId, Instant at) {
        Ballot ballot = new Ballot();
        ballot.voteId = voteId;
        ballot.memberId = memberId;
        ballot.optionId = optionId;
        ballot.castAt = at;
        return ballot;
    }

    public void change(long newOptionId, Instant at) {
        this.optionId = newOptionId;
        this.castAt = at;
    }

    public long getMemberId() {
        return memberId;
    }

    public long getOptionId() {
        return optionId;
    }
}
