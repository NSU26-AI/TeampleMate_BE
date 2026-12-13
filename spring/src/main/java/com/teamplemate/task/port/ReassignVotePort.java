/*
 * 재배분 투표를 여는 포트. 투표 엔진은 A 도메인 소유이고, B는 선택지를 검증한 뒤 만들어 달라고 요청한다
 * (분담안 2절 "도메인→투표 생성", API 명세 ReassignVote / VoteOptionInput).
 *
 * 누가 부르나: task 도메인의 재배분 유스케이스.
 * 무엇을 부르나: 인터페이스만 있다. 실제 구현(Adapter)은 A의 투표 서비스가 완성되면 연결한다.
 *
 * A 연동 때 확인할 것: 구현은 호출자의 트랜잭션에 참여해야 한다고 기대한다(B의 변경이 롤백되면 투표도 남지 않아야 한다).
 *
 * 검증을 record 생성자에 두는 이유: 잘못된 선택지는 객체 자체를 만들 수 없으므로 투표 엔진까지 가지 않는다.
 */
package com.teamplemate.task.port;

import com.teamplemate.shared.port.OpenedVote;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/** 재배분 투표 생성. */
public interface ReassignVotePort {

    /**
     * @param roomId   방 ID
     * @param taskId   재배분 대상 할 일 ID
     * @param closesAt 투표 마감 시각
     * @param options  검증을 통과한 선택지 3개
     * @return 만들어진 투표(A102 응답 Vote 를 채울 값)
     */
    OpenedVote open(long roomId, long taskId, Instant closesAt, Options options);

    /** 선택지가 뽑혔을 때 할 일에 적용할 동작. */
    enum Action {
        /** 마감을 미룬다. */
        POSTPONE,
        /** 담당자를 바꾼다. */
        HANDOVER,
        /** 체크리스트를 줄여 범위를 좁힌다. */
        REDUCE_SCOPE
    }

    /**
     * 투표 선택지 하나. 동작마다 필요한 매개변수만 채우고 나머지는 null 이어야 한다(명세: 관계없는 매개변수는 거절).
     *
     * <ul>
     *   <li>POSTPONE: newDueAt</li>
     *   <li>HANDOVER: targetMemberId</li>
     *   <li>REDUCE_SCOPE: remainingStepIds, newStepTexts. 한쪽은 빈 목록이어도 되지만 둘 다 비면 안 된다
     *       (체크리스트는 최소 1개, ERD 4절)</li>
     * </ul>
     *
     * @throws IllegalArgumentException label 이 공백이거나, action 이 없거나, 위 조합을 어길 때
     */
    record Option(
            String label,
            Action action,
            Instant newDueAt,
            Long targetMemberId,
            List<Long> remainingStepIds,
            List<String> newStepTexts) {

        public Option {
            if (label == null || label.isBlank()) {
                throw new IllegalArgumentException("선택지 label 은 비어 있을 수 없습니다.");
            }
            if (action == null) {
                throw new IllegalArgumentException("선택지 action 은 필수입니다.");
            }

            // 각 매개변수는 "자기 동작일 때만 있고, 아니면 null" 이어야 한다. 있음 여부와 동작 일치 여부를 비교한다.
            boolean reduceScope = action == Action.REDUCE_SCOPE;
            if ((newDueAt != null) != (action == Action.POSTPONE)
                    || (targetMemberId != null) != (action == Action.HANDOVER)
                    || (remainingStepIds != null) != reduceScope
                    || (newStepTexts != null) != reduceScope) {
                throw new IllegalArgumentException(action + " 에 필요한 매개변수가 없거나 관계없는 매개변수가 있습니다.");
            }

            if (reduceScope) {
                // List.copyOf 는 null 원소에 NPE 를 던지므로, 다른 검증과 같은 예외가 되도록 먼저 확인한다.
                if (remainingStepIds.stream().anyMatch(Objects::isNull)
                        || newStepTexts.stream().anyMatch(Objects::isNull)) {
                    throw new IllegalArgumentException("체크리스트 목록에는 null 을 담을 수 없습니다.");
                }
                if (remainingStepIds.isEmpty() && newStepTexts.isEmpty()) {
                    throw new IllegalArgumentException("범위를 줄여도 체크리스트는 최소 1개가 남아야 합니다.");
                }
                // 투표를 만든 뒤 원본 목록이 바뀌어도 선택지 내용은 그대로여야 한다.
                remainingStepIds = List.copyOf(remainingStepIds);
                newStepTexts = List.copyOf(newStepTexts);
            }
        }
    }

    /**
     * 재배분 투표의 선택지 묶음. 정확히 3개이고 동작마다 1개씩이다(명세 ReassignVote).
     *
     * @throws IllegalArgumentException 개수가 3개가 아니거나 빠진 동작이 있을 때
     */
    record Options(List<Option> values) {

        public Options {
            // 동작 종류 수가 3개이므로, 3개이면서 서로 다른 동작이 3가지면 "각 1개"가 성립한다.
            if (values == null
                    || values.size() != Action.values().length
                    || values.stream().anyMatch(Objects::isNull)
                    || values.stream().map(Option::action).distinct().count() != Action.values().length) {
                throw new IllegalArgumentException("선택지는 POSTPONE, HANDOVER, REDUCE_SCOPE 를 각 1개씩 담아야 합니다.");
            }
            values = List.copyOf(values);
        }
    }
}
