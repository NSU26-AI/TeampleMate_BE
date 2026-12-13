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
import java.util.function.UnaryOperator;

/** 규칙 제안 투표를 만들 수 있는지 판단하는 객체. 필드가 없어(상태 없음) 여러 스레드가 함께 써도 안전하다. */
public final class RuleProposalPolicy {

    /**
     * 팀에 보이는 문구에 팀원 이름·닉네임이 들어 있는지 검사한다.
     *
     * <p>공백이나 보이지 않는 문자를 끼워 넣거나 영문 대소문자를 바꾸거나 한글을 풀어써도(NFD) 찾는다. 문장부호·기호를 끼워
     * 넣거나("민.영") 전각 문자로 바꿔 써도 찾는다. 부분 문자열로 비교하므로, 이름이 다른 단어의 일부로 나와도 true 다(놓쳐서
     * 익명성이 깨지는 것보다 거절하는 쪽을 택한다).
     * 공백·문장부호·기호를 지우고 비교하므로 단어 경계를 넘어 거절될 수도 있다. 예: 이름이 "민영"이면 "고민 영상"과
     * "고민. 영상"도 true 다.
     *
     * <p>비교는 네 번 하고 하나라도 걸리면 true 다. ① 기본 형태({@code toComparable}). ② 전각을 반각으로 바꾼 형태
     * ({@code toHalfWidth}): "^^"처럼 기호로만 된 닉네임을 전각("＾＾")으로 적은 것까지 잡는다. ③ 느슨한 형태
     * ({@code toLoose}): 문장부호, 기호, 결합 문자, 아래아까지 지워 우회를 막는다. ④ 원문에서 문장부호와 기호를 먼저 지운 뒤
     * ③을 적용한 형태({@code toStripped}): NFKC 를 하면 글자로 바뀌는 기호("™"→"TM")를 잡는다.
     * 단, 다듬은 뒤 이름이 두 글자 미만이면 ③④는 쓰지 않는다(예: "곰!"이 "곰"이 되어 관계없는 문구까지 거절되는 것을 막는다).
     *
     * @param texts       제안 문구와 선택지 전부
     * @param memberNames 방 팀원의 이름·닉네임 목록. null 이나 공백뿐인 항목은 무시한다
     * @return 어느 문구에든 이름이 하나라도 있으면 true
     */
    public boolean containsMemberName(List<String> texts, Collection<String> memberNames) {
        // 뒤의 값은 비교에 쓸 이름의 최소 글자 수다. 0글자는 모든 문구에 "포함"되므로 어느 비교든 1 이상이어야 하고,
        // 글자를 지우는 느슨한 비교는 한 글자만 남으면 오탐이 너무 많아 2 이상으로 한다.
        return matches(texts, memberNames, RuleProposalPolicy::toComparable, 1)
                || matches(texts, memberNames, RuleProposalPolicy::toHalfWidth, 1)
                || matches(texts, memberNames, RuleProposalPolicy::toLoose, 2)
                || matches(texts, memberNames, RuleProposalPolicy::toStripped, 2);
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

    // 이름과 문구를 같은 방식(normalize)으로 다듬은 뒤, 어느 문구에든 이름이 부분 문자열로 들어 있는지 본다.
    private static boolean matches(
            List<String> texts, Collection<String> memberNames, UnaryOperator<String> normalize, int minLength) {
        // 글자 수는 length()가 아니라 코드포인트로 센다. 이모지처럼 char 2개를 쓰는 글자를 두 글자로 세지 않기 위해서다.
        List<String> names = memberNames.stream()
                .filter(Objects::nonNull)
                .map(normalize)
                .filter(name -> name.codePointCount(0, name.length()) >= minLength)
                .toList();

        return texts.stream().map(normalize).anyMatch(text -> names.stream().anyMatch(text::contains));
    }

    // 전각 문자를 반각으로 바꾼 뒤 기본 형태로 다듬는다.
    private static String toHalfWidth(String value) {
        // NFKC 는 "모양만 다른" 호환 문자를 대표 문자로 바꾼다(전각 "Ｓ"→"S", 전각 마침표 "．"→".").
        return toComparable(Normalizer.normalize(value, Normalizer.Form.NFKC));
    }

    // 느슨한 비교용 형태: 반각 형태에서 문장부호, 기호, 결합 문자, 아래아까지 지운다. 이름 사이에 끼워 넣는 우회를 막는다.
    private static String toLoose(String value) {
        // \p{P}: 문장부호(. , _ ! 등), \p{S}: 기호(♥ ^ + 등), \p{M}: 앞 글자에 덧붙는 결합 문자(아래 점, 테두리 등).
        // 119E(아래아), 11A2(쌍아래아): 가운뎃점처럼 쓰는 "ㆍ"(U+318D)는 NFKC 뒤 119E 가 된다. 분류상 글자라서 따로 지정한다.
        String removed = toHalfWidth(value).replaceAll("[\\p{P}\\p{S}\\p{M}\\x{119E}\\x{11A2}]+", "");
        // 풀어쓴 자모 사이에 기호가 끼어 있었다면 지운 뒤에야 서로 붙으므로, 완성형으로 한 번 더 합친다.
        return Normalizer.normalize(removed, Normalizer.Form.NFC);
    }

    // 원문에서 문장부호와 기호를 먼저 지운 뒤 느슨한 형태로 바꾼다.
    // NFKC 를 먼저 하면 "™"은 "TM", "´"은 공백+결합 문자로 바뀌어 기호 규칙을 빠져나갈 수 있기 때문이다.
    private static String toStripped(String value) {
        return toLoose(value.replaceAll("[\\p{P}\\p{S}]+", ""));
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
