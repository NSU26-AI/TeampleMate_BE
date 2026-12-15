/*
 * 개표 규칙(ERD 4절 투표): 최다 득표가 하나면 확정, 동률·무투표는 방장이 고른다. DB 없는 순수 계산이다.
 * 누가 부르나: 마감 처리와 투표 조회·방장 결정.
 */
package com.teamplemate.vote.service;

import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class TallyPolicy {

    /**
     * @param optionIds 선택지 ID(화면 순서)
     * @param counts    선택지별 득표수. 표가 없는 선택지는 없어도 된다
     */
    public Tally tally(List<Long> optionIds, Map<Long, Integer> counts) {
        int top = optionIds.stream().mapToInt(id -> counts.getOrDefault(id, 0)).max().orElse(0);
        if (top == 0) {
            // 아무도 고르지 않았으면 방장이 모든 선택지 중에서 고른다
            return new Tally(null, List.copyOf(optionIds), true);
        }
        List<Long> leaders = optionIds.stream().filter(id -> counts.getOrDefault(id, 0) == top).toList();
        return new Tally(leaders.size() == 1 ? leaders.getFirst() : null, leaders, false);
    }

    /**
     * @param winnerId 단독 최다일 때만 값이 있다
     * @param tiedIds  방장이 고를 수 있는 선택지
     * @param noVotes  표가 하나도 없었는지
     */
    public record Tally(Long winnerId, List<Long> tiedIds, boolean noVotes) {
    }
}
