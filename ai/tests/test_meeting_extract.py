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
    {"speakerKey": "2", "startMs": 3000, "endMs": 4000, "text": "12월 20일까지 초안을 내겠습니다."},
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
