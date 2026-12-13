/*
 * 임시 어댑터: A 구현이 오면 지운다.
 * A의 계획, 마일스톤 서비스가 아직 없으므로 항상 "마일스톤 없음"으로 답한다.
 * 그래서 A 연동 전 실행 서버에서는 마일스톤 마감을 근거로 한 위험 판정이 나오지 않는다.
 */
package com.teamplemate.conversation.port;

import java.time.LocalDate;
import java.util.Optional;
import org.springframework.stereotype.Component;

@Component
public class NoMilestoneAdapter implements MilestonePort {

    @Override
    public Optional<LocalDate> dueOn(long roomId, long milestoneId) {
        return Optional.empty();
    }
}
