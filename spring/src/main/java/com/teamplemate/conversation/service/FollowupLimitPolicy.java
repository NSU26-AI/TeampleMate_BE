/*
 * 팔로업 하루 1회 정책(F-11). 같은 방에서 같은 사람에게는 하루 1회까지만 묻는다.
 *
 * 누가 부르나: conversation 도메인의 질문 보내기(도구 send_message)가 질문을 저장하기 전에 호출한다.
 *              false 를 받으면 호출자가 429 FOLLOWUP_LIMIT 으로 거절한다.
 * 무엇을 부르나: 아무것도 부르지 않는다. DB, 스프링 컨테이너, 시스템 시계에 의존하지 않는다.
 *
 * 왜 Java 코드에 두나: 이 제한은 LLM 이 아니라 코드가 지키는 규칙이다(PRD F-11, CLAUDE.md 7절).
 * 동시에 들어온 요청까지 막는 것은 followups 의 (방, 팀원, 현지 날짜) UNIQUE 제약의 몫이며(ERD),
 * 이 정책도 같은 "현지 날짜" 기준을 쓴다.
 */
package com.teamplemate.conversation.service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

/**
 * 팔로업 질문 가능 여부 판단 객체. 필드가 없어(상태 없음) 여러 스레드가 함께 써도 안전하다.
 *
 * <p>"하루"는 직전 24시간이나 UTC 날짜가 아니라 방 timezone 의 현지 날짜다.
 */
public final class FollowupLimitPolicy {

    /**
     * 지금 이 사람에게 팔로업 질문을 보낼 수 있는지 판단한다.
     *
     * @param previousAskedAt 이전에 질문한 시각 목록. 호출자가 같은 방·같은 사람으로 거른 것이어야 하며,
     *                        순서는 상관없다. 기록이 없으면 빈 목록
     * @param now             현재 시각(호출자가 넘긴다). previousAskedAt과 now는 모두 방 시계(roomNow, 데모 시간 이동 반영)
     *                        기준
     * @param roomZone        방의 timezone
     * @return 오늘(방 현지 날짜) 질문한 적이 없으면 true, 한 번이라도 있으면 false
     */
    public boolean canAsk(List<Instant> previousAskedAt, Instant now, ZoneId roomZone) {
        // 지금이 방 timezone 으로 며칠인지 구한다.
        LocalDate today = LocalDate.ofInstant(now, roomZone);

        // 이전 질문 시각도 같은 timezone 의 날짜로 바꿔 비교한다. 오늘 날짜가 하나도 없어야 물을 수 있다.
        // (stream().noneMatch 는 목록의 어떤 항목도 조건에 맞지 않으면 true 다. 빈 목록도 true.)
        return previousAskedAt.stream()
                .noneMatch(askedAt -> LocalDate.ofInstant(askedAt, roomZone).equals(today));
    }
}
