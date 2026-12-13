/*
 * RuleProposalPolicy(규칙 제안 투표의 문구·호출 시점 정책, F-13)의 단위 테스트.
 *
 * 무엇을 검증하나: create_rule_vote 도구를 실행하기 전에 코드가 지키는 두 규칙이다
 * (PRD "코드가 지키는 규칙", CLAUDE.md 7절).
 *  1. 팀에 보이는 문구(제안 문구와 선택지)에 팀원 이름·닉네임이 있으면 거절한다. 익명성을 지키기 위해서다.
 *  2. 고충 처리 트리거(COMPLAINT_BATCH)와 정기 점검(HOURLY)에서만 호출할 수 있다.
 *     고충을 접수하자마자 꺼내면 누가 말했는지 추측할 수 있기 때문이다.
 *
 * 범위: 이 정책은 true/false만 돌려준다. 그 값을 보고 도구 호출을 거절하는 것은 호출자의 몫이다.
 * 검토·승인 기록, 게시 시각(기본 21:00), 게시 이력 검사는 여기서 다루지 않는다.
 * 문구는 모두 지어낸 규칙 제안이며 실제 고충 내용이 아니다.
 */
package com.teamplemate.complaint.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.teamplemate.agentrun.service.TriggerType;
import java.text.Normalizer;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class RuleProposalPolicyTest {

    // 방 팀원의 이름·닉네임 목록. 실제로는 호출자가 방에서 조회해 넘긴다.
    private static final List<String> MEMBER_NAMES = List.of("민영", "Sohyeon");

    private final RuleProposalPolicy policy = new RuleProposalPolicy();

    // --- 이름 필터 ---

    @Test
    @DisplayName("제안 문구에 팀원 닉네임이 있으면 걸러낸다")
    void 문구에_이름이_있으면_참() {
        List<String> texts = List.of("민영 님은 회의 10분 전에 알려 주기", "알림 보내기", "그대로 두기");

        assertThat(policy.containsMemberName(texts, MEMBER_NAMES)).isTrue();
    }

    @Test
    @DisplayName("선택지에만 팀원 닉네임이 있어도 걸러낸다")
    void 선택지에만_이름이_있어도_참() {
        // 첫 번째 문구만 검사하는 구현을 막기 위해 이름을 마지막 선택지에 둔다.
        List<String> texts = List.of("회의 참석 규칙을 정할까요?", "10분 전에 알리기", "민영이 알림 맡기");

        assertThat(policy.containsMemberName(texts, MEMBER_NAMES)).isTrue();
    }

    @Test
    @DisplayName("닉네임 글자 사이에 공백을 넣어도 걸러낸다")
    void 공백을_끼워_넣어도_참() {
        List<String> texts = List.of("민 영 님은 미리 알려 주기");

        assertThat(policy.containsMemberName(texts, MEMBER_NAMES)).isTrue();
    }

    @Test
    @DisplayName("닉네임의 영문 대소문자를 바꿔도 걸러낸다")
    void 대소문자가_달라도_참() {
        List<String> texts = List.of("sohyeon 님이 회의록 정리하기");

        assertThat(policy.containsMemberName(texts, MEMBER_NAMES)).isTrue();
    }

    @Test
    @DisplayName("문구의 한글을 풀어쓴 형태(NFD)로 보내도 걸러낸다")
    void 풀어쓴_한글이어도_참() {
        // NFD는 "민"을 자모 3개(ㅁ, ㅣ, ㄴ)로 저장한다. 화면에는 똑같이 보이지만 코드값이 달라,
        // 정규화 없이 비교하면 이름이 그대로 팀에 게시된다.
        String decomposed = Normalizer.normalize("민영 님은 미리 알려 주기", Normalizer.Form.NFD);

        assertThat(policy.containsMemberName(List.of(decomposed), MEMBER_NAMES)).isTrue();
    }

    @Test
    @DisplayName("닉네임 글자 사이에 폭 없는 공백(U+200B)을 넣어도 걸러낸다")
    void 폭_없는_공백을_끼워_넣어도_참() {
        // 화면에는 "민영"으로 보이지만 \s 에는 잡히지 않는 서식 문자(Cf)다.
        List<String> texts = List.of("민\u200B영 님은 미리 알려 주기");

        assertThat(policy.containsMemberName(texts, MEMBER_NAMES)).isTrue();
    }

    @Test
    @DisplayName("닉네임 글자 사이에 한글 채움 문자(U+3164)를 넣어도 걸러낸다")
    void 한글_채움_문자를_끼워_넣어도_참() {
        // U+3164 는 빈칸처럼 보이지만 분류상 글자(Lo)라서 공백·서식 문자 규칙으로는 지워지지 않는다.
        List<String> texts = List.of("민\u3164영 님은 미리 알려 주기");

        assertThat(policy.containsMemberName(texts, MEMBER_NAMES)).isTrue();
    }

    @Test
    @DisplayName("닉네임 글자 사이에 변이 선택자(U+FE0F)를 넣어도 걸러낸다")
    void 변이_선택자를_끼워_넣어도_참() {
        // 변이 선택자는 앞 글자의 모양만 고르는 결합 문자(Mn)라 화면에 보이지 않고, 공백·서식 문자 규칙에도 잡히지 않는다.
        List<String> texts = List.of("민\uFE0F영 님은 미리 알려 주기");

        assertThat(policy.containsMemberName(texts, MEMBER_NAMES)).isTrue();
    }

    @Test
    @DisplayName("이름 목록이 풀어쓴 형태(NFD)이고 문구가 완성형(NFC)이어도 걸러낸다")
    void 이름_목록이_풀어쓴_한글이어도_참() {
        // 문구만 정규화하고 이름은 그대로 두는 구현을 막는다.
        List<String> names = List.of(Normalizer.normalize("민영", Normalizer.Form.NFD));
        List<String> texts = List.of("민영 님은 미리 알려 주기");

        assertThat(policy.containsMemberName(texts, names)).isTrue();
    }

    @Test
    @DisplayName("문구와 선택지에 팀원 이름이 없으면 통과시킨다")
    void 이름이_없으면_거짓() {
        List<String> texts = List.of("회의에 늦을 때의 규칙을 정할까요?", "10분 전에 알리기", "그대로 두기");

        assertThat(policy.containsMemberName(texts, MEMBER_NAMES)).isFalse();
    }

    @Test
    @DisplayName("이름 목록의 빈 문자열, 공백, null은 이름으로 치지 않는다")
    void 빈_이름은_무시() {
        // 빈 문자열은 모든 문구에 "포함"되므로, 거르지 않으면 모든 제안이 거절된다.
        // List.of는 null을 담을 수 없어 Arrays.asList를 쓴다.
        List<String> names = Arrays.asList("", "  ", null);
        List<String> texts = List.of("회의에 늦을 때의 규칙을 정할까요?", "10분 전에 알리기");

        assertThat(policy.containsMemberName(texts, names)).isFalse();
    }

    @Test
    @DisplayName("이름 목록에 빈 값이 섞여 있어도 나머지 이름은 걸러낸다")
    void 빈_이름_뒤의_이름도_검사() {
        // 빈 값을 만나자마자 false로 끝내는 구현을 막는다.
        List<String> names = Arrays.asList("", "  ", null, "민영");
        List<String> texts = List.of("민영 님은 미리 알려 주기");

        assertThat(policy.containsMemberName(texts, names)).isTrue();
    }

    @Test
    @DisplayName("문장부호를 닉네임 글자 사이에 넣어도 걸러낸다")
    void 문장부호_우회() {
        assertThat(policy.containsMemberName(List.of("민.영 님은 미리"), List.of("민영"))).isTrue();
    }

    @Test
    @DisplayName("기호를 닉네임 글자 사이에 넣어도 걸러낸다")
    void 기호_우회() {
        assertThat(policy.containsMemberName(List.of("민♥영 님은 미리"), List.of("민영"))).isTrue();
    }

    @Test
    @DisplayName("닉네임 글자 사이에 전각 마침표를 넣어도 걸러낸다")
    void 전각_마침표() {
        // 전각 마침표(U+FF0E)는 반각 마침표와 코드값이 다르다.
        assertThat(policy.containsMemberName(List.of("민．영"), List.of("민영"))).isTrue();
    }

    @Test
    @DisplayName("닉네임의 영문을 전각 문자로 바꿔도 걸러낸다")
    void 전각_영문() {
        // 전각 영문(U+FF21~)은 화면에서 반각과 비슷하게 읽히지만 코드값이 다르다.
        assertThat(policy.containsMemberName(List.of("Ｓｏｈｙｅｏｎ 님"), List.of("Sohyeon"))).isTrue();
    }

    @Test
    @DisplayName("닉네임에 들어 있는 기호를 빼고 적어도 걸러낸다")
    void 이름에_기호() {
        assertThat(policy.containsMemberName(List.of("김 민수 님"), List.of("김_민수"))).isTrue();
    }

    @Test
    @DisplayName("기호로만 된 닉네임도 그대로 적으면 걸러낸다")
    void 기호뿐인_닉네임() {
        // 기호를 지우는 비교만 하면 이름이 빈 문자열이 되어 놓치므로, 원래 형태 비교가 남아 있어야 한다.
        assertThat(policy.containsMemberName(List.of("^^ 님"), List.of("^^"))).isTrue();
    }

    @Test
    @DisplayName("기호를 빼면 한 글자만 남는 닉네임은 그 한 글자로 거절하지 않는다")
    void 한글자_남는_닉네임() {
        // "곰" 한 글자로 비교하면 관계없는 문구까지 거절된다.
        assertThat(policy.containsMemberName(List.of("곰 인형 가져오기"), List.of("곰!"))).isFalse();
    }

    @Test
    @DisplayName("아래아를 가운뎃점처럼 닉네임 글자 사이에 넣어도 걸러낸다")
    void 아래아_우회() {
        // U+318D 는 가운뎃점처럼 쓰이지만 분류상 글자(Lo)라서 문장부호·기호 규칙으로는 지워지지 않는다.
        assertThat(policy.containsMemberName(List.of("민ㆍ영 님은 미리"), List.of("민영"))).isTrue();
    }

    @Test
    @DisplayName("쌍아래아를 닉네임 글자 사이에 넣어도 걸러낸다")
    void 쌍아래아_우회() {
        assertThat(policy.containsMemberName(List.of("민ᆢ영 님은 미리"), List.of("민영"))).isTrue();
    }

    @Test
    @DisplayName("기호로만 된 닉네임을 전각 문자로 적어도 걸러낸다")
    void 기호뿐인_닉네임_전각() {
        // 느슨한 비교에서는 이름이 빈 문자열이 되므로, 기호를 남긴 채 전각만 반각으로 바꾸는 비교가 필요하다.
        assertThat(policy.containsMemberName(List.of("＾＾ 님"), List.of("^^"))).isTrue();
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {
        "민´영", // 양음 부호: NFKC 를 하면 공백과 결합 문자로 바뀐다.
        "민™영", // 상표 기호: NFKC 를 하면 영문 "TM"(글자)으로 바뀌어 기호 규칙에 걸리지 않는다.
        "민̣영", // 아래 점(결합 문자)
        "민⃣영" // 키캡 테두리(결합 문자)
    })
    @DisplayName("NFKC로 모양이 바뀌는 기호나 결합 문자를 닉네임 글자 사이에 넣어도 걸러낸다")
    void 기호와_결합_문자_우회(String text) {
        assertThat(policy.containsMemberName(List.of(text), List.of("민영"))).isTrue();
    }

    @Test
    @DisplayName("풀어쓴 한글(NFD)의 자모 사이에 문장부호를 넣어도 걸러낸다")
    void 자모_사이_문장부호_우회() {
        // 기호를 지운 뒤에 다시 합치지(NFC) 않으면 자모가 떨어진 채로 남아 이름과 달라진다.
        String decomposed = Normalizer.normalize("민영", Normalizer.Form.NFD);
        String text = String.join(".", decomposed.split(""));

        assertThat(policy.containsMemberName(List.of(text), List.of("민영"))).isTrue();
    }

    // --- 호출 시점 ---

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = TriggerType.class, names = {"COMPLAINT_BATCH", "HOURLY"})
    @DisplayName("규칙 제안 투표는 고충 처리 트리거와 정기 점검에서 만들 수 있다")
    void 허용_트리거(TriggerType trigger) {
        assertThat(policy.isAllowedTrigger(trigger)).isTrue();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(
            value = TriggerType.class,
            mode = EnumSource.Mode.EXCLUDE,
            names = {"COMPLAINT_BATCH", "HOURLY"})
    @DisplayName("그 밖의 트리거에서는 규칙 제안 투표를 만들 수 없다(답장 처리 중 즉시 게시 금지 포함)")
    void 거절_트리거(TriggerType trigger) {
        assertThat(policy.isAllowedTrigger(trigger)).isFalse();
    }

    @Test
    @DisplayName("트리거는 ERD agent_runs.trigger_kind의 7종이다")
    void 트리거는_7종() {
        // 위의 거절 테스트는 "나머지 전부"를 돌기 때문에, 종류가 빠지면 조용히 검사 대상이 줄어든다.
        assertThat(TriggerType.values())
                .extracting(Enum::name)
                .containsExactlyInAnyOrder(
                        "HOURLY",
                        "REPLY",
                        "MINUTES_READY",
                        "VOTE_CLOSED",
                        "ASSIGNMENT_REJECTED",
                        "COMPLAINT_BATCH",
                        "PRE_SUBMISSION");
    }
}
