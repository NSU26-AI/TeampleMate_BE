/* 투표 선택지(ERD vote_options). parameters는 action별 실행 값이며 만든 뒤 바꾸지 않는다. */
package com.teamplemate.vote.entity;

import com.teamplemate.shared.entity.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.util.Map;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "vote_options")
public class VoteOption extends BaseEntity {

    @Column(nullable = false, updatable = false)
    private long voteId;

    @Column(nullable = false, updatable = false, length = 300)
    private String label;

    @Column(nullable = false, updatable = false, length = 30)
    private String action;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, updatable = false)
    private Map<String, Object> parameters;

    @Column(nullable = false, updatable = false)
    private int position;

    /** JPA가 DB에서 읽을 때만 쓴다. */
    protected VoteOption() {
    }

    public static VoteOption of(long voteId, String label, String action, Map<String, Object> parameters,
            int position) {
        VoteOption option = new VoteOption();
        option.voteId = voteId;
        option.label = label;
        option.action = action;
        option.parameters = parameters;
        option.position = position;
        return option;
    }

    public long getVoteId() {
        return voteId;
    }

    public String getLabel() {
        return label;
    }

    public String getAction() {
        return action;
    }

    public Map<String, Object> getParameters() {
        return parameters;
    }
}
