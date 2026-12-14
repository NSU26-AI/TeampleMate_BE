/*
 * 규칙 제안의 게시 조건과 승인 만료 정책(F-20).
 *
 * 누가 부르나: complaint 도메인의 규칙 게시와 승인 대기 처리(서비스는 이후 이슈에서 만든다)가 호출한다.
 *              호출자는 검토·승인·게시 이력을 저장 데이터에서 읽어 넘긴다. 도구 호출 인자로 받은
 *              "통과했음" 값을 그대로 넘기면 안 된다(ERD "익명 고충"의 우회 금지 규칙).
 * 무엇을 부르나: 아무것도 부르지 않는다. DB, 스프링 컨테이너, 시스템 시계에 의존하지 않는다.
 *
 * 왜 Java 코드에 두나: 사람 확인 없이 고충이 팀에 올라가면 안 되므로, LLM 이 아니라 코드가 지킨다
 * (PRD F-20, CLAUDE.md 7절).
 *
 * 여기서 다루지 않는 것: 검토·승인이 같은 제안 버전·content_hash 를 가리키는지, 게시 시각(고충 배치 시각),
 * 허용 트리거, 닉네임 포함 여부. 게시 서비스가 따로 검사해야 한다(트리거·닉네임은 RuleProposalPolicy).
 */
package com.teamplemate.complaint.service;

import java.time.Duration;
import java.time.Instant;

/** 규칙 제안을 게시해도 되는지 판단하는 객체. 바뀌는 필드가 없어(상태 없음) 여러 스레드가 함께 써도 안전하다. */
public final class RulePublishPolicy {

    // 제보자가 답할 수 있는 시간. "24시간 안에 답이 없으면 게시하지 않고 종료"(PRD F-20).
    private static final Duration APPROVAL_TIMEOUT = Duration.ofHours(24);

    /**
     * 규칙 제안을 지금 게시해도 되는지 판단한다.
     *
     * @param reviewPassed     검토 에이전트의 통과 기록이 있는가
     * @param fromComplaint    고충에서 나온 제안인가(false 면 데이터 패턴 제안)
     * @param approval         제보자 승인 상태. 승인 기록이 없으면 null. 데이터 패턴 제안은 null 이어야 한다
     * @param alreadyPublished 이미 게시한 제안인가
     * @return 모든 게시 조건을 만족하면 true
     */
    public boolean canPublish(
            boolean reviewPassed, boolean fromComplaint, ApprovalStatus approval, boolean alreadyPublished) {
        // 검토 통과는 출처와 상관없이 필수다. 이미 게시한 제안은 같은 투표가 두 번 올라가지 않게 막는다.
        if (!reviewPassed || alreadyPublished) {
            return false;
        }
        // 데이터만 보고 만든 제안은 동의를 구할 제보자가 없으므로 확인 카드를 건너뛴다.
        // 그런데도 승인 기록이 붙어 있다면 고충 제안의 출처가 잘못 매핑됐을 수 있다. 제보자가 대기·거절한
        // 제안이 팀에 올라가지 않도록, 상태와 상관없이 게시를 막는다.
        if (!fromComplaint) {
            return approval == null;
        }
        // 고충 제안은 APPROVED 하나만 허용한다. 대기·거절·만료·기록 없음(null)은 모두 게시하지 않는다.
        return approval == ApprovalStatus.APPROVED;
    }

    /** 승인 요청의 응답 기한(요청 후 24시간). 두 시각 모두 방 시계 기준이다. */
    public Instant expiresAt(Instant requestedAt) {
        return requestedAt.plus(APPROVAL_TIMEOUT);
    }

    /** 저장해 둔 응답 기한이 지났는지 판단한다. 정확히 기한인 순간도 만료다. */
    public boolean isPast(Instant expiresAt, Instant now) {
        // "만료 시각보다 이전이 아니다"로 비교한다. 서버가 꺼져 있다가 한참 뒤에 확인해도 만료가 된다
        return !now.isBefore(expiresAt);
    }

    /**
     * 승인 요청이 만료됐는지 판단한다.
     *
     * @param requestedAt 제보자에게 승인을 요청한 시각. 방 시계(roomNow) 기준
     * @param now         판단 기준 시각. 방 시계(roomNow) 기준으로 호출자가 넘긴다(데모 시간 이동 F-17 대응)
     * @return 요청 후 24시간이 되었거나 지났으면 true
     */
    public boolean isExpired(Instant requestedAt, Instant now) {
        return isPast(expiresAt(requestedAt), now);
    }
}
