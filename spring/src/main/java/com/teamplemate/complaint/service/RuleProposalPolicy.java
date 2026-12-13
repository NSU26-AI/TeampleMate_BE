/*
 * 규칙 제안 투표의 문구와 호출 시점 정책(F-13).
 *
 * 누가 부르나: complaint 도메인의 규칙 투표 만들기(도구 create_rule_vote)가 투표를 만들기 전에 호출한다.
 *              이름이 들어 있거나 허용되지 않은 트리거이면 호출자가 거절한다.
 * 무엇을 부르나: 아무것도 부르지 않는다. DB, 스프링 컨테이너, 시스템 시계에 의존하지 않는다.
 *              팀원 이름·닉네임 목록은 호출자가 방에서 조회해 넘긴다.
 *
 * 왜 Java 코드에 두나: 두 규칙 모두 LLM 이 아니라 코드가 지키는 규칙이다(PRD "코드가 지키는 규칙",
 * CLAUDE.md 7절). 검토·승인 기록, 게시 시각, 게시 이력 검사는 여기서 다루지 않는다.
 */
package com.teamplemate.complaint.service;

import com.teamplemate.agentrun.service.TriggerType;
import java.text.Normalizer;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** 규칙 제안 투표를 만들 수 있는지 판단하는 객체. 필드가 없어(상태 없음) 여러 스레드가 함께 써도 안전하다. */
public final class RuleProposalPolicy {

    /**
     * 팀에 보이는 문구에 팀원 이름·닉네임이 들어 있는지 검사한다.
     *
     * <p>공백이나 보이지 않는 문자를 끼워 넣거나 영문 대소문자를 바꾸거나 한글을 풀어써도(NFD) 찾는다. 부분 문자열로 비교하므로, 이름이 다른 단어의
     * 일부로 나와도 true 다(놓쳐서 익명성이 깨지는 것보다 거절하는 쪽을 택한다).
     * 공백을 지우고 비교하므로 단어 경계를 넘어 거절될 수도 있다. 예: 이름이 "민영"이면 "고민 영상"도 true 다.
     *
     * @param texts       제안 문구와 선택지 전부
     * @param memberNames 방 팀원의 이름·닉네임 목록. null 이나 공백뿐인 항목은 무시한다
     * @return 어느 문구에든 이름이 하나라도 있으면 true
     */
    public boolean containsMemberName(List<String> texts, Collection<String> memberNames) {
        // 빈 문자열은 모든 문구에 "포함"된 것으로 판정되므로, 다듬은 뒤 비어 있는 이름은 뺀다.
        List<String> names = memberNames.stream()
                .filter(Objects::nonNull)
                .map(RuleProposalPolicy::toComparable)
                .filter(name -> !name.isEmpty())
                .toList();

        // 문구도 이름과 같은 방식으로 다듬어야 서로 비교할 수 있다.
        return texts.stream()
                .map(RuleProposalPolicy::toComparable)
                .anyMatch(text -> names.stream().anyMatch(text::contains));
    }

    /**
     * 이 트리거의 실행에서 규칙 제안 투표를 만들 수 있는지 판단한다.
     *
     * <p>고충을 접수하자마자 꺼내면 누가 말했는지 추측할 수 있으므로, 고충 일괄 처리와 정기 점검만 허용한다.
     *
     * @param trigger 현재 실행의 트리거
     * @return COMPLAINT_BATCH 또는 HOURLY 이면 true
     */
    public boolean isAllowedTrigger(TriggerType trigger) {
        // 허용 목록 방식이라 트리거 종류가 늘어나도 기본은 거절이다.
        return trigger == TriggerType.COMPLAINT_BATCH || trigger == TriggerType.HOURLY;
    }

    // 비교용 형태로 바꾼다: 공백·보이지 않는 문자 제거, NFC 정규화, 소문자.
    private static String toComparable(String value) {
        // (?U) 는 \s 가 전각 공백, 줄바꿈 없는 공백 같은 유니코드 공백까지 잡게 하는 옵션이다.
        // 공백이 아니어도 화면에 안 보여 이름을 끊을 수 있는 문자를 함께 지운다.
        //  - \p{Cf}: 폭 없는 공백(U+200B) 같은 서식 문자
        //  - 034F: 결합 문자 연결자, 115F·1160·3164·FFA0: 한글 채움 문자
        //  - FE00~FE0F, E0100~E01EF, 180B~180D: 앞 글자의 모양만 고르는 변이 선택자(몽골 문자용 포함)
        String compact = value.replaceAll("(?U)[\\s\\p{Cf}\\x{034F}\\x{115F}\\x{1160}\\x{3164}\\x{FFA0}\\x{FE00}-\\x{FE0F}\\x{E0100}-\\x{E01EF}\\x{180B}-\\x{180D}]+", "");
        // 풀어쓴 한글(NFD, 자모가 따로 저장됨)은 화면에는 같아 보여도 코드값이 달라 비교에 걸리지 않는다.
        // 그래서 NFC(완성형)로 합친다. 자모 사이에 공백을 끼운 경우도 합쳐지도록 공백 제거 뒤에 한다.
        String composed = Normalizer.normalize(compact, Normalizer.Form.NFC);
        // Locale.ROOT: 서버의 언어 설정에 따라 소문자 변환 결과가 달라지지 않게 한다.
        return composed.toLowerCase(Locale.ROOT);
    }
}
