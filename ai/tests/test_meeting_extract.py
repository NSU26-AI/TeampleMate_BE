"""회의록 추출 API(POST /internal/v1/meetings/extract) 테스트 (이슈 #81).

부르는 쪽은 Spring이고 대상은 app.main의 엔드포인트와 nodes/meeting_extract.py다.

    Spring → 토큰 확인 → 본문 검증 → LLM(가짜) → 코드 검사(_sanitize) → ExtractResponse

LLM은 FakeGemini로 대신한다. 네트워크를 호출하지 않는다. LLM이 규칙을 어긴 답을 해도
코드가 바로잡는지가 핵심이다.
"""

import json
import logging
from collections.abc import Iterator
from typing import Any

import pytest
from fastapi.testclient import TestClient

from tests.fakes import FakeGemini, text_response

_PATH = "/internal/v1/meetings/extract"
_TOKEN = "test-service-token"
_AUTH = {"Authorization": f"Bearer {_TOKEN}"}

# 가짜 회의. 0 제안, 1 동의, 2 보류성 발언, 3 날짜가 나온 발언, 4 담당 자원
_UTTERANCES = [
    {"speakerKey": "1", "startMs": 0, "endMs": 1000, "text": "발표 자료는 슬라이드 10장으로 만들자."},
    {"speakerKey": "2", "startMs": 1000, "endMs": 2000, "text": "좋아요, 그렇게 해요."},
    {"speakerKey": "1", "startMs": 2000, "endMs": 3000, "text": "역할 분담은 나중에 정하자."},
    {"speakerKey": "2", "startMs": 3000, "endMs": 4000, "text": "제가 12월 20일까지 초안을 내겠습니다."},
    {"speakerKey": "3", "startMs": 4000, "endMs": 5000, "text": "자료 조사는 제가 할게요."},
]


def _payload(**overrides: Any) -> dict[str, Any]:
    base: dict[str, Any] = {"utterances": _UTTERANCES, "memberNicknames": ["가나", "다라"]}
    return {**base, **overrides}


def _decision(text: str, status: str, indexes: list[int]) -> dict[str, Any]:
    return {"text": text, "status": status, "sourceUtteranceIndexes": indexes}


def _candidate(**overrides: Any) -> dict[str, Any]:
    base: dict[str, Any] = {
        "title": "자료 조사",
        "description": "발표 자료 조사",
        "volunteerSpeakerKey": None,
        "dueAt": None,
        "requiredSkills": [],
        "estimatedMinutes": None,
        "stepTexts": [],
        "sourceUtteranceIndexes": [4],
    }
    return {**base, **overrides}


def _llm(decisions: list[Any] | None = None, candidates: list[Any] | None = None) -> str:
    return json.dumps(
        {
            "summary": "발표 자료를 논의했다.",
            "decisions": decisions or [],
            "taskCandidates": candidates or [],
        }
    )


@pytest.fixture
def overrides() -> Iterator[dict[Any, Any]]:
    from app.main import app

    yield app.dependency_overrides
    app.dependency_overrides.clear()


def _client(overrides: dict[Any, Any], fake: FakeGemini) -> TestClient:
    from app.config import Settings
    from app.deps import get_llm_client, get_settings
    from app.llm.client import LLMClient
    from app.main import app

    settings = Settings(spring_service_token=_TOKEN)
    overrides[get_settings] = lambda: settings
    overrides[get_llm_client] = lambda: LLMClient(client=fake, model=settings.model_id)
    return TestClient(app)


def _post(overrides: dict[Any, Any], llm_text: str, **payload: Any) -> Any:
    fake = FakeGemini(text_response(llm_text))
    return _client(overrides, fake).post(_PATH, json=_payload(**payload), headers=_AUTH)


def test_동의가_있는_결정은_DECIDED로_근거와_함께_돌려준다(overrides: dict[Any, Any]) -> None:
    """제안(0)과 동의(1)가 근거인 결정은 DECIDED를 유지한다."""
    response = _post(overrides, _llm([_decision("슬라이드 10장", "DECIDED", [1, 0])]))

    assert response.status_code == 200
    assert response.json()["decisions"] == [
        _decision("슬라이드 10장", "DECIDED", [0, 1])  # 오름차순 정리
    ]
    assert response.json()["summary"] == "발표 자료를 논의했다."


def test_동의_표현이_없으면_DECIDED도_DEFERRED로_내린다(overrides: dict[Any, Any]) -> None:
    """LLM이 DECIDED라고 해도 근거 발언에 동의 표현이 없으면 보류다.

    막는 사고: 한 사람의 의견이 팀 결정으로 확정되는 것.
    """
    response = _post(overrides, _llm([_decision("역할 분담", "DECIDED", [2])]))

    assert response.json()["decisions"][0]["status"] == "DEFERRED"


def test_존재하지_않는_근거_인덱스는_지운다(overrides: dict[Any, Any]) -> None:
    response = _post(overrides, _llm([_decision("슬라이드 10장", "DECIDED", [0, 1, 99, -1])]))

    assert response.json()["decisions"][0]["sourceUtteranceIndexes"] == [0, 1]


def test_근거가_하나도_남지_않은_결정과_후보는_뺀다(overrides: dict[Any, Any]) -> None:
    response = _post(
        overrides,
        _llm(
            [_decision("지어낸 결정", "DECIDED", [50])],
            [_candidate(sourceUtteranceIndexes=[77])],
        ),
    )

    body = response.json()
    assert body["decisions"] == []
    assert body["taskCandidates"] == []


def test_마감과_담당자_언급이_없으면_null이다(overrides: dict[Any, Any]) -> None:
    """LLM이 근거 발언에 없는 마감·담당자·예상 시간을 채워도 null로 바꾼다.

    발언 2("역할 분담은 나중에 정하자")는 숫자도 없고 말한 화자(1)가 담당자 3과 다르다.
    """
    response = _post(
        overrides,
        _llm(
            candidates=[
                _candidate(
                    sourceUtteranceIndexes=[2],
                    volunteerSpeakerKey="3",
                    dueAt="2026-12-20",
                    estimatedMinutes=60,
                )
            ]
        ),
    )

    candidate = response.json()["taskCandidates"][0]
    assert candidate["volunteerSpeakerKey"] is None
    assert candidate["dueAt"] is None
    assert candidate["estimatedMinutes"] is None


def test_근거에_있는_마감과_자원자는_유지한다(overrides: dict[Any, Any]) -> None:
    response = _post(
        overrides,
        _llm(
            candidates=[
                _candidate(
                    title="초안 작성",
                    sourceUtteranceIndexes=[3],
                    volunteerSpeakerKey="2",
                    dueAt="2026-12-20",
                ),
                _candidate(sourceUtteranceIndexes=[4], volunteerSpeakerKey="3"),
            ]
        ),
    )

    first, second = response.json()["taskCandidates"]
    assert first["candidateKey"] == "c1"
    assert first["volunteerSpeakerKey"] == "2"
    assert first["dueAt"] == "2026-12-20"
    assert second["candidateKey"] == "c2"
    assert second["volunteerSpeakerKey"] == "3"
    assert second["dueAt"] is None


def test_날짜로_읽을_수_없는_마감은_null이다(overrides: dict[Any, Any]) -> None:
    response = _post(
        overrides,
        _llm(candidates=[_candidate(sourceUtteranceIndexes=[3], dueAt="다음 주 금요일")]),
    )

    assert response.json()["taskCandidates"][0]["dueAt"] is None


def test_모델에_발언을_JSON_데이터로_보내고_temperature는_0이다(overrides: dict[Any, Any]) -> None:
    """발언은 지시문이 아니라 입력으로만 보내고 시각은 보내지 않는다."""
    fake = FakeGemini(text_response(_llm()))

    _client(overrides, fake).post(_PATH, json=_payload(), headers=_AUTH)

    call = fake.calls[0]
    sent = json.loads(call["contents"])
    assert sent["utterances"][1] == {"index": 1, "speakerKey": "2", "text": "좋아요, 그렇게 해요."}
    assert sent["memberNicknames"] == ["가나", "다라"]
    assert "슬라이드" not in call["config"].system_instruction
    assert call["config"].temperature == 0


def test_전송_스키마에는_패턴_키워드가_없다(overrides: dict[Any, Any]) -> None:
    """Gemini가 지원하지 않는 키워드(pattern)가 스키마에 실리면 모든 추출이 실패한다."""
    fake = FakeGemini(text_response(_llm()))

    _client(overrides, fake).post(_PATH, json=_payload(), headers=_AUTH)

    assert "pattern" not in json.dumps(fake.calls[0]["config"].response_json_schema)


def test_형식이_틀린_답이_2번_이어지면_422_EXTRACTION_FAILED(overrides: dict[Any, Any]) -> None:
    fake = FakeGemini(text_response("not json"), text_response("{}"))

    response = _client(overrides, fake).post(_PATH, json=_payload(), headers=_AUTH)

    assert response.status_code == 422
    assert response.json()["code"] == "EXTRACTION_FAILED"


def test_토큰이_없으면_401(overrides: dict[Any, Any]) -> None:
    fake = FakeGemini(text_response(_llm()))

    response = _client(overrides, fake).post(_PATH, json=_payload())

    assert response.status_code == 401


def test_빈_발언_목록은_400(overrides: dict[Any, Any]) -> None:
    response = _post(overrides, _llm(), utterances=[])

    assert response.status_code == 400


def test_로그에_전사_원문과_요약이_없다(
    overrides: dict[Any, Any], caplog: pytest.LogCaptureFixture
) -> None:
    caplog.set_level(logging.DEBUG)

    _post(overrides, _llm([_decision("슬라이드 10장", "DECIDED", [0, 1])]))

    logs = caplog.text
    assert "슬라이드" not in logs
    assert "그렇게 해요" not in logs
    assert "발표 자료를 논의했다" not in logs
    assert "minutes_extract.v1" in logs


# ---------------------------------------------------------------- 수정 라운드 1 (I-1~I-3)

def _utts(*items: tuple[str, str]) -> list[dict[str, Any]]:
    return [
        {"speakerKey": s, "startMs": i * 1000, "endMs": i * 1000 + 900, "text": t}
        for i, (s, t) in enumerate(items)
    ]


@pytest.mark.parametrize(
    "reply",
    [
        "동의하지 않아요.",
        "찬성 못 하겠어요.",
        "저는 반대예요. 좋아요는 아니고요.",
        "그건 싫어요, 좋은 생각 같지 않아요.",
        "book 읽어 봤는데 look 이 부분은 별로예요.",  # ok가 book·look에 걸리면 안 된다
    ],
)
def test_부정문이나_오탐은_동의로_치지_않는다(overrides: dict[Any, Any], reply: str) -> None:
    utterances = _utts(("1", "발표는 10장으로 하자."), ("2", reply))

    response = _post(
        overrides,
        _llm([_decision("10장", "DECIDED", [0, 1])]),
        utterances=utterances,
    )

    assert response.json()["decisions"][0]["status"] == "DEFERRED"


def test_영어_ok는_단어일_때만_동의다(overrides: dict[Any, Any]) -> None:
    utterances = _utts(("1", "발표는 10장으로 하자."), ("2", "ok 그렇게 가요"))

    response = _post(
        overrides, _llm([_decision("10장", "DECIDED", [0, 1])]), utterances=utterances
    )

    assert response.json()["decisions"][0]["status"] == "DECIDED"


def test_제안자_본인의_동의_발언만_인용하면_DEFERRED(overrides: dict[Any, Any]) -> None:
    """다른 화자의 동의가 없으면 결정이 아니다. 근거 첫 발언의 화자를 제안자로 본다."""
    utterances = _utts(("1", "10장으로 하자."), ("1", "좋아요, 그렇게 해요."))

    response = _post(
        overrides, _llm([_decision("10장", "DECIDED", [0, 1])]), utterances=utterances
    )

    assert response.json()["decisions"][0]["status"] == "DEFERRED"


def test_숫자는_있으나_날짜가_다르거나_무관하면_마감은_null(overrides: dict[Any, Any]) -> None:
    utterances = _utts(("2", "슬라이드 10장 정도로 하겠습니다."), ("3", "12월 21일에 만나요."))

    response = _post(
        overrides,
        _llm(
            candidates=[
                _candidate(sourceUtteranceIndexes=[0], dueAt="2026-12-20"),
                _candidate(sourceUtteranceIndexes=[1], dueAt="2026-12-20"),
            ]
        ),
        utterances=utterances,
    )

    assert [c["dueAt"] for c in response.json()["taskCandidates"]] == [None, None]


@pytest.mark.parametrize("spoken", ["12월 20일까지요.", "12/20까지 해요.", "2026-12-20 까지요."])
def test_근거_발언의_월일과_일치하면_마감을_남긴다(overrides: dict[Any, Any], spoken: str) -> None:
    response = _post(
        overrides,
        _llm(candidates=[_candidate(sourceUtteranceIndexes=[0], dueAt="2026-12-20")]),
        utterances=_utts(("2", spoken)),
    )

    assert response.json()["taskCandidates"][0]["dueAt"] == "2026-12-20"


@pytest.mark.parametrize("due", ["20261220", "2026-W51-1", "2026-12-20T09:00:00+09:00"])
def test_YYYY_MM_DD가_아닌_마감_형식은_null(overrides: dict[Any, Any], due: str) -> None:
    response = _post(
        overrides,
        _llm(candidates=[_candidate(sourceUtteranceIndexes=[0], dueAt=due)]),
        utterances=_utts(("2", "12월 20일까지요.")),
    )

    assert response.json()["taskCandidates"][0]["dueAt"] is None


def test_예상_시간은_분_시간_단위가_있을_때만_남긴다(overrides: dict[Any, Any]) -> None:
    utterances = _utts(("2", "슬라이드 10장 만들게요."), ("2", "한 30분 걸려요."), ("2", "두 시간이면 돼요."))

    response = _post(
        overrides,
        _llm(
            candidates=[
                _candidate(sourceUtteranceIndexes=[0], estimatedMinutes=30),
                _candidate(sourceUtteranceIndexes=[1], estimatedMinutes=30),
                _candidate(sourceUtteranceIndexes=[2], estimatedMinutes=120),
            ]
        ),
        utterances=utterances,
    )

    assert [c["estimatedMinutes"] for c in response.json()["taskCandidates"]] == [None, 30, 120]


def test_제안만_한_화자는_자원자가_아니다(overrides: dict[Any, Any]) -> None:
    """근거 발언에 자원 표현(제가, 할게, 하겠 등)이 있는 화자만 자원자로 인정한다."""
    utterances = _utts(("1", "자료 조사가 필요해요."), ("3", "그건 제가 할게요."))

    response = _post(
        overrides,
        _llm(
            candidates=[
                _candidate(sourceUtteranceIndexes=[0, 1], volunteerSpeakerKey="1"),
                _candidate(sourceUtteranceIndexes=[0, 1], volunteerSpeakerKey="3"),
            ]
        ),
        utterances=utterances,
    )

    assert [c["volunteerSpeakerKey"] for c in response.json()["taskCandidates"]] == [None, "3"]


# ---------------------------------------------------------------- 수정 라운드 2

@pytest.mark.parametrize("reply", ["알겠습니다.", "알겠어요.", "좋겠어요.", "네 알겠어요"])
def test_알겠습니다류는_자원자가_아니다(overrides: dict[Any, Any], reply: str) -> None:
    utterances = _utts(("1", "자료 조사 필요해요."), ("2", reply))

    response = _post(
        overrides,
        _llm(candidates=[_candidate(sourceUtteranceIndexes=[0, 1], volunteerSpeakerKey="2")]),
        utterances=utterances,
    )

    assert response.json()["taskCandidates"][0]["volunteerSpeakerKey"] is None


@pytest.mark.parametrize("reply", ["안 좋아요.", "별로예요.", "글쎄요, 좋긴 한데 모르겠어요."])
def test_완곡한_거절은_동의가_아니다(overrides: dict[Any, Any], reply: str) -> None:
    utterances = _utts(("1", "발표는 10장으로 하자."), ("2", reply))

    response = _post(
        overrides, _llm([_decision("10장", "DECIDED", [0, 1])]), utterances=utterances
    )

    assert response.json()["decisions"][0]["status"] == "DEFERRED"


def test_정상_동의는_DECIDED로_통과한다(overrides: dict[Any, Any]) -> None:
    utterances = _utts(("1", "발표는 10장으로 하자."), ("2", "네 좋아요 그렇게 해요"))

    response = _post(
        overrides, _llm([_decision("10장", "DECIDED", [0, 1])]), utterances=utterances
    )

    assert response.json()["decisions"][0]["status"] == "DECIDED"


def test_안건처럼_안이_들어간_말은_부정으로_보지_않는다(overrides: dict[Any, Any]) -> None:
    utterances = _utts(("1", "발표는 10장으로 하자."), ("2", "안건 확인했고 좋아요."))

    response = _post(
        overrides, _llm([_decision("10장", "DECIDED", [0, 1])]), utterances=utterances
    )

    assert response.json()["decisions"][0]["status"] == "DECIDED"


# ---- 예상 시간: LLM 숫자는 버리고 코드가 근거 발언에서 환산한다 (CLAUDE.md 7절) ----


def _minutes(overrides: dict[Any, Any], text_list: list[str], llm_minutes: int | None) -> Any:
    """발언들을 근거로 가리키는 후보 1개를 추출해 estimatedMinutes를 돌려준다."""
    utterances = _utts(*[("2", t) for t in text_list])
    response = _post(
        overrides,
        _llm(
            candidates=[
                _candidate(
                    sourceUtteranceIndexes=list(range(len(text_list))),
                    estimatedMinutes=llm_minutes,
                )
            ]
        ),
        utterances=utterances,
    )
    return response.json()["taskCandidates"][0]["estimatedMinutes"]


@pytest.mark.parametrize(
    ("texts", "llm_minutes", "expected"),
    [
        (["2시간이면 돼요"], 600, 120),  # LLM이 틀린 숫자를 내도 발언 값으로 덮는다
        (["30분 걸려요"], 5, 30),
        (["한 시간 반 걸려요"], None, 90),
        (["1.5시간 정도요"], None, 90),
        (["2시간 30분이요"], None, 150),
        (["반 시간이면 돼요"], None, 30),
        (["두 시간이면 돼요"], 1, 120),
        (["다 하면 되겠네요"], 60, None),  # 시간 표현 없음 + LLM 숫자는 버린다
        (["30분이나 2시간 걸려요"], 30, None),  # 서로 다른 값 → 모호
        (["세 분이 같이 하면 돼요"], 180, None),  # 사람 수의 "분"
        (["두 분은 쉬세요"], 120, None),
        (["30분이면 돼요", "네 30분이요"], None, 30),  # 같은 값 반복은 하나
        (["8일 걸려요 11000분"], None, None),  # 7일 초과
    ],
)
def test_예상_시간은_코드가_근거_발언에서_환산한다(
    overrides: dict[Any, Any], texts: list[str], llm_minutes: int | None, expected: int | None
) -> None:
    assert _minutes(overrides, texts, llm_minutes) == expected


def test_근거_발언이_없는_후보는_예상_시간이_null이다(overrides: dict[Any, Any]) -> None:
    # 근거가 없으면 후보 자체가 빠지므로(규칙 1) 시간이 남을 길이 없다
    response = _post(
        overrides,
        _llm(candidates=[_candidate(sourceUtteranceIndexes=[], estimatedMinutes=60)]),
    )
    assert response.json()["taskCandidates"] == []
