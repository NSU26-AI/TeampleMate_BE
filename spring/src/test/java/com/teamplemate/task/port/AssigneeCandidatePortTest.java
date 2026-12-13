package com.teamplemate.task.port;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.teamplemate.task.port.AssigneeCandidatePort.AssigneeProfile;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 담당 후보 포트가 돌려주는 AssigneeProfile 값 객체의 불변식 검증.
 *
 * <p>배분 점수는 Spring이 이 값으로 계산하므로, 잘못된 값은 생성 시점에 막는다.
 * record 매개변수 순서: memberId, skills, availableMinutes, examWeek.
 */
class AssigneeCandidatePortTest {

    @Test
    @DisplayName("가용 시간(availableMinutes)이 음수면 거절한다")
    void rejectsNegativeAvailableMinutes() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new AssigneeProfile(1L, Set.of(), -1, false));
    }

    @Test
    @DisplayName("skills가 null이면 거절한다")
    void rejectsNullSkills() {
        // 스킬이 없는 사람은 null이 아니라 빈 Set으로 표현한다.
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new AssigneeProfile(1L, null, 0, false));
    }

    @Test
    @DisplayName("skills에 null 원소가 있으면 거절한다")
    void rejectsNullSkillElement() {
        Set<String> source = new HashSet<>();
        source.add(null);

        assertThatIllegalArgumentException()
                .isThrownBy(() -> new AssigneeProfile(1L, source, 0, false));
    }

    @Test
    @DisplayName("원본 skills Set을 바꿔도 프로필에는 반영되지 않는다")
    void copiesSkills() {
        Set<String> source = new HashSet<>(Set.of("발표"));
        AssigneeProfile profile = new AssigneeProfile(1L, source, 0, false);

        source.add("디자인");

        assertThat(profile.skills()).containsExactly("발표");
    }
}
