package com.teamplemate.task.port;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.shared.port.OpenedVote;
import com.teamplemate.shared.port.OpenedVote.OpenedOption;
import com.teamplemate.task.port.ReassignVotePort.Action;
import com.teamplemate.task.port.ReassignVotePort.Option;
import com.teamplemate.task.port.ReassignVotePort.Options;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 재배분 투표 선택지의 계약 검증 (API 명세 ReassignVote, VoteOptionInput).
 *
 * <p>투표 엔진은 A 도메인 소유이므로, B는 투표를 만들기 전에 record 생성자에서 선택지를 검증한다.
 * Option의 매개변수 순서: label, action, newDueAt, targetMemberId, remainingStepIds, newStepTexts.
 */
class ReassignVotePortTest {

    private static final Instant DUE = Instant.parse("2026-12-15T10:00:00Z");

    // 정상 선택지 3종. 각 동작에 필요한 매개변수만 채우고 나머지는 null이다.
    private static Option postpone() {
        return new Option("마감 연기", Action.POSTPONE, DUE, null, null, null);
    }

    private static Option handover() {
        return new Option("담당 교체", Action.HANDOVER, null, 2L, null, null);
    }

    private static Option reduceScope() {
        return new Option("범위 축소", Action.REDUCE_SCOPE, null, null, List.of(1L), List.of("핵심만 정리"));
    }

    @Test
    @DisplayName("POSTPONE, HANDOVER, REDUCE_SCOPE가 각 1개면 선택지를 만든다")
    void acceptsOneOfEachAction() {
        assertThatCode(() -> new Options(List.of(postpone(), handover(), reduceScope())))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("선택지가 2개면 거절한다")
    void rejectsTwoOptions() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Options(List.of(postpone(), handover())));
    }

    @Test
    @DisplayName("개수가 3개여도 POSTPONE이 2개면 거절한다")
    void rejectsDuplicatedAction() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Options(List.of(postpone(), postpone(), handover())));
    }

    @Test
    @DisplayName("POSTPONE에 newDueAt이 없으면 거절한다")
    void rejectsPostponeWithoutNewDueAt() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Option("마감 연기", Action.POSTPONE, null, null, null, null));
    }

    @Test
    @DisplayName("POSTPONE에 관계없는 targetMemberId가 있으면 거절한다")
    void rejectsPostponeWithTargetMember() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Option("마감 연기", Action.POSTPONE, DUE, 2L, null, null));
    }

    @Test
    @DisplayName("HANDOVER에 targetMemberId가 없으면 거절한다")
    void rejectsHandoverWithoutTarget() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Option("담당 교체", Action.HANDOVER, null, null, null, null));
    }

    @Test
    @DisplayName("REDUCE_SCOPE에 newStepTexts가 없으면 거절한다")
    void rejectsReduceScopeWithoutNewStepTexts() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Option("범위 축소", Action.REDUCE_SCOPE, null, null, List.of(1L), null));
    }

    @Test
    @DisplayName("REDUCE_SCOPE의 두 목록이 모두 비어 있으면 거절한다(체크리스트는 최소 1개)")
    void rejectsReduceScopeWithBothListsEmpty() {
        // 남길 항목도 새 항목도 없으면 적용 뒤 체크리스트가 0개가 된다(ERD 4절).
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Option("범위 축소", Action.REDUCE_SCOPE, null, null, List.of(), List.of()));
    }

    @Test
    @DisplayName("REDUCE_SCOPE는 한쪽 목록만 비어 있으면 만들 수 있다")
    void acceptsReduceScopeWithOneEmptyList() {
        // 남기기만 하거나, 전부 새 항목으로 바꾸는 축소를 둘 다 허용한다.
        assertThatCode(() -> {
                    new Option("범위 축소", Action.REDUCE_SCOPE, null, null, List.of(1L), List.of());
                    new Option("범위 축소", Action.REDUCE_SCOPE, null, null, List.of(), List.of("핵심만 정리"));
                })
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("REDUCE_SCOPE에 remainingStepIds가 없으면 거절한다")
    void rejectsReduceScopeWithoutRemainingStepIds() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Option("범위 축소", Action.REDUCE_SCOPE, null, null, null, List.of("핵심만 정리")));
    }

    @Test
    @DisplayName("action이 null이면 거절한다")
    void rejectsNullAction() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Option("선택지", null, null, null, null, null));
    }

    @Test
    @DisplayName("REDUCE_SCOPE의 두 목록에 null 원소가 있으면 거절한다")
    void rejectsNullElementsInStepLists() {
        // Arrays.asList는 null 원소를 담을 수 있는 목록을 만든다(List.of는 불가).
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Option(
                        "범위 축소", Action.REDUCE_SCOPE, null, null, Arrays.asList(1L, null), List.of()));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Option(
                        "범위 축소", Action.REDUCE_SCOPE, null, null, List.of(), Arrays.asList("정리", null)));
    }

    @Test
    @DisplayName("선택지 목록에 null 원소가 있으면 거절한다")
    void rejectsNullOption() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Options(Arrays.asList(postpone(), handover(), null)));
    }

    @Test
    @DisplayName("Fake는 voteId와 optionId를 1부터 늘리고 선택지의 동작 이름을 돌려준다")
    void fakeReturnsOpenedVote() {
        FakeReassignVotePort port = new FakeReassignVotePort();
        Options options = new Options(List.of(postpone(), handover(), reduceScope()));

        OpenedVote first = port.open(10L, 20L, DUE, options);
        OpenedVote second = port.open(10L, 21L, DUE, options);

        assertThat(first).isEqualTo(new OpenedVote(1L, "OPEN", DUE, List.of(
                new OpenedOption(1L, "마감 연기", "POSTPONE"),
                new OpenedOption(2L, "담당 교체", "HANDOVER"),
                new OpenedOption(3L, "범위 축소", "REDUCE_SCOPE"))));
        assertThat(second.voteId()).isEqualTo(2L);
        assertThat(second.options()).extracting(OpenedOption::optionId).containsExactly(4L, 5L, 6L);
    }

    @Test
    @DisplayName("label이 공백뿐이면 거절한다")
    void rejectsBlankLabel() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new Option("  ", Action.POSTPONE, DUE, null, null, null));
    }

    @Test
    @DisplayName("생성한 뒤 원본 목록을 바꿔도 선택지는 3개로 유지된다")
    void copiesSourceList() {
        List<Option> source = new ArrayList<>(List.of(postpone(), handover(), reduceScope()));
        Options options = new Options(source);

        source.clear();

        assertThat(options.values()).hasSize(3);
    }
}
