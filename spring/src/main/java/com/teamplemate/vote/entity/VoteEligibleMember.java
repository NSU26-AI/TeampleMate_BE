/* 투표를 만들 때의 유권자 스냅샷(ERD vote_eligible_members). 나중에 들어온 팀원은 넣지 않는다. */
package com.teamplemate.vote.entity;

import com.teamplemate.shared.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;

@Entity
@Table(name = "vote_eligible_members")
public class VoteEligibleMember extends BaseEntity {

    @Column(nullable = false, updatable = false)
    private long voteId;

    @Column(nullable = false, updatable = false)
    private long memberId;

    /** JPA가 DB에서 읽을 때만 쓴다. */
    protected VoteEligibleMember() {
    }

    public static VoteEligibleMember of(long voteId, long memberId) {
        VoteEligibleMember member = new VoteEligibleMember();
        member.voteId = voteId;
        member.memberId = memberId;
        return member;
    }

    public long getMemberId() {
        return memberId;
    }
}
