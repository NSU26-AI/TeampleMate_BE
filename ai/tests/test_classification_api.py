"""고충 분류 API(POST /internal/v1/complaint-classifications) 테스트 (이슈 #30 Task 3).

부르는 쪽은 Spring이고 흐름은 검토 API와 같다.

    Spring → 토큰 확인 → 본문 검증 → run_classification(nodes/classifier.py)
           → ClassificationResponse

분류 결과의 저장, 팀원 이름이 섞인 요약의 교체, 심각한 고충의 처리는 Spring의 일이라 여기서
다루지 않는다. 분류 함수와 스키마는 test_classifier.py가 확인한다.

LLM은 tests/fakes.py의 FakeGemini로 대신한다. 네트워크를 호출하지 않는다.
여기 나오는 고충 문장은 모두 지어낸 예시다. 실제 고충 내용을 넣지 않는다.
"""

import json
import logging
from collections.abc import Iterator
from typing import Any

import pytest
from fastapi.testclient import TestClient
from google.genai import errors

from tests.fakes import FakeGemini, text_response

_PATH = "/internal/v1/complaint-classifications"
# 테스트용 가짜 서비스 토큰. 실제 비밀값이 아니다
_TOKEN = "test-service-token"
_AUTH = {"Authorization": f"Bearer {_TOKEN}"}
_SUMMARY = "회의 시작이 자주 늦어진다는 고충"


def _payload(**overrides: Any) -> dict[str, Any]:
    """Spring이 보내는 모양(camelCase)의 분류 요청. 내용은 지어낸 예시다.

    Args:
        **overrides: 바꿔 넣을 필드. 예: _payload(text="다른 예시")
    """
    base: dict[str, Any] = {
        "roomId": "7",
        "complaintId": "42",
        "text": "가상의 예시입니다. 회의에 늦게 시작하는 일이 잦아요.",
    }
    return {**base, **overrides}


def _answer(**overrides: Any) -> Any:
    """모델이 분류 결과를 JSON 글로 답하는 가짜 응답."""
    body = {"category": "ATTENDANCE", "summary": _SUMMARY, "serious": False}
    return text_response(json.dumps({**body, **overrides}, ensure_ascii=False))


@pytest.fixture
def overrides() -> Iterator[dict[Any, Any]]:
    """앱의 dependency_overrides를 빌려주고 테스트가 끝나면 비운다."""
    from app.main import app

    yield app.dependency_overrides
    app.dependency_overrides.clear()


def _client(
    overrides: dict[Any, Any],
    fake: FakeGemini,
    *,
    token: str | None = _TOKEN,
    **settings_values: Any,
) -> TestClient:
    """설정과 LLM을 가짜로 바꾼 테스트 클라이언트를 만든다.

    Args:
        overrides: overrides 픽스처
        fake: LLMClient에 주입할 가짜 SDK 객체
        token: 서버에 설정된 서비스 토큰. None이면 설정하지 않은 서버
        **settings_values: 그 밖의 설정값. 예: model_id="..."
    """
    from app.config import Settings
    from app.deps import get_llm_client, get_settings
    from app.llm.client import LLMClient
    from app.main import app

    settings = Settings(spring_service_token=token, **settings_values)
    overrides[get_settings] = lambda: settings
    overrides[get_llm_client] = lambda: LLMClient(
        client=fake, model=settings.model_id
    )
    return TestClient(app)


def _assert_error(response: Any, status: int, code: str) -> dict[str, Any]:
    """공통 오류 형식(API 명세 1절)을 확인하고 본문을 돌려준다."""
    assert response.status_code == status
    body = response.json()
    assert set(body) == {"code", "message", "requestId", "fieldErrors"}
    assert body["code"] == code
    assert body["message"]
    assert body["requestId"] == response.headers["X-Request-Id"]
    assert isinstance(body["fieldErrors"], list)
    return body


def _assert_failure_logged(
    caplog: pytest.LogCaptureFixture, request_id: str, error_name: str
) -> None:
    """고충 ID(987654), 요청 ID, 예외 클래스 이름이 한 줄에 함께 남았는지 본다."""
    assert any(
        "987654" in message and request_id in message and error_name in message
        for message in (record.getMessage() for record in caplog.records)
    )


# ── 정상 경로 ──


@pytest.mark.parametrize(
    ("category", "serious"),
    [
        ("ATTENDANCE", False),
        ("DELAY", False),
        ("WORKLOAD", False),
        ("NO_RESPONSE", False),
        ("UNVERIFIABLE", True),
    ],
)
def test_분류_결과와_버전을_돌려준다(
    overrides: dict[Any, Any], category: str, serious: bool
) -> None:
    """200과 {category, summary, serious, modelId, promptVersion}만 돌려준다.

    막는 사고: 원문이 응답에 되돌아오거나, 어떤 모델·프롬프트의 분류인지 모르는 것.
    """
    fake = FakeGemini(_answer(category=category, serious=serious))
    client = _client(overrides, fake)

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    assert response.status_code == 200
    assert response.json() == {
        "category": category,
        "summary": _SUMMARY,
        "serious": serious,
        "modelId": "gemini-3.5-flash-lite",
        "promptVersion": "classify.v1",
    }
    assert len(fake.calls) == 1


def test_모델_ID는_설정값을_따른다(overrides: dict[Any, Any]) -> None:
    """응답의 modelId와 호출 모델은 설정의 model_id다 (ai.md 7절).

    막는 사고: 모델 ID를 코드에 적어 설정을 바꿔도 반영되지 않는 것.
    """
    fake = FakeGemini(_answer())
    client = _client(overrides, fake, model_id="test-model")

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    assert response.status_code == 200
    assert response.json()["modelId"] == "test-model"
    assert fake.calls[0]["model"] == "test-model"


def test_원문은_모델_input에만_실린다(overrides: dict[Any, Any]) -> None:
    """API로 들어온 원문은 모델의 input에만 있고 instructions에는 없다.

    막는 사고: 엔드포인트가 원문을 지시문에 이어 붙이는 것.
    """
    fake = FakeGemini(_answer())
    client = _client(overrides, fake)
    text = "가상의 예시 문장 지시문에 섞이면 안 됨"

    response = client.post(_PATH, json=_payload(text=text), headers=_AUTH)

    assert response.status_code == 200
    assert text in fake.calls[0]["contents"]
    assert text not in fake.calls[0]["config"].system_instruction


def test_형식이_한_번_틀리면_다시_불러_성공한다(overrides: dict[Any, Any]) -> None:
    """첫 답이 형식에 맞지 않으면 1번 더 부르고 둘째 답을 쓴다 (ai.md 2절).

    막는 사고: 한 번의 형식 오류로 분류가 실패하는 것.
    """
    fake = FakeGemini(text_response("분류 결과입니다"), _answer())
    client = _client(overrides, fake)

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    assert response.status_code == 200
    assert response.json()["category"] == "ATTENDANCE"
    assert len(fake.calls) == 2


def test_성공_로그에는_버전만_남고_원문과_요약은_없다(
    overrides: dict[Any, Any], caplog: pytest.LogCaptureFixture
) -> None:
    """성공하면 고충 ID, 모델, 프롬프트·스키마 버전을 남기고 원문과 요약은 남기지 않는다.

    막는 사고: 고충 원문이나 요약이 로그에 남는 것, 실행 기록이 없는 것 (ai.md 6, 7절).
    """
    caplog.set_level(logging.DEBUG)
    text = "로그에-남으면-안-되는-가상-원문"
    summary = "로그에-남으면-안-되는-가상-요약"
    client = _client(overrides, FakeGemini(_answer(summary=summary)))

    response = client.post(
        _PATH, json=_payload(complaintId="987654", text=text), headers=_AUTH
    )

    assert response.status_code == 200
    for expected in (
        "987654",
        "gemini-3.5-flash-lite",
        "classify.v1",
        "classification_result.v1",
    ):
        assert expected in caplog.text
    assert text not in caplog.text
    assert summary not in caplog.text


# ── 인증 거절 (401) ──


@pytest.mark.parametrize(
    ("server_token", "headers"),
    [
        (_TOKEN, {}),
        (_TOKEN, {"Authorization": "Bearer wrong"}),
        (_TOKEN, {"Authorization": f"Basic {_TOKEN}"}),
        (_TOKEN, {"Authorization": _TOKEN}),
        (None, {"Authorization": "Bearer "}),
        (None, _AUTH),
    ],
    ids=[
        "헤더_없음",
        "틀린_토큰",
        "Basic_방식",
        "Bearer_없음",
        "서버_토큰_없음_빈_토큰",
        "서버_토큰_없음_아무_토큰",
    ],
)
def test_서비스_토큰이_아니면_401이고_모델을_부르지_않는다(
    overrides: dict[Any, Any], server_token: str | None, headers: dict[str, str]
) -> None:
    """서비스 토큰이 없거나 틀리면 401 UNAUTHENTICATED이고 모델을 부르지 않는다.

    막는 사고: Spring이 아닌 호출자가 임의의 글을 분류시키는 것.
    """
    fake = FakeGemini(_answer())
    client = _client(overrides, fake, token=server_token)

    response = client.post(_PATH, json=_payload(), headers=headers)

    _assert_error(response, 401, "UNAUTHENTICATED")
    assert fake.calls == []


# ── 요청 본문 거절 (400) ──


def test_정의_밖_필드는_400이고_원문과_키를_되돌리지_않는다(
    overrides: dict[Any, Any], caplog: pytest.LogCaptureFixture
) -> None:
    """계약에 없는 필드는 400 VALIDATION_ERROR이고 모델을 부르지 않는다.

    막는 사고: 제보자 식별자 같은 값을 받아들이거나, 오류 응답·로그에 원문이 실리는 것.
    """
    caplog.set_level(logging.DEBUG)
    fake = FakeGemini(_answer())
    client = _client(overrides, fake)
    key = "가상-추가-키"
    text = "되돌아오면-안-되는-가상-원문"

    response = client.post(
        _PATH,
        json=_payload(text=text, **{key: "감자"}),
        headers=_AUTH,
    )

    body = _assert_error(response, 400, "VALIDATION_ERROR")
    assert [item["field"] for item in body["fieldErrors"]] == ["body"]
    for secret in (key, text, "감자"):
        assert secret not in response.text
        assert secret not in caplog.text
    assert fake.calls == []


@pytest.mark.parametrize(
    ("changes", "field"),
    [
        ({"roomId": "0"}, "roomId"),
        ({"complaintId": 42}, "complaintId"),
        ({"text": "  \n "}, "text"),
        ({"text": None}, "text"),
    ],
    ids=["방_ID_0", "고충_ID_숫자형", "공백_원문", "원문_null"],
)
def test_계약에_어긋난_본문은_400(
    overrides: dict[Any, Any], changes: dict[str, Any], field: str
) -> None:
    """ID는 문자열 BIGINT, text는 비어 있지 않은 문자열이어야 한다.

    막는 사고: 빈 글을 모델에 보내 분류 결과를 지어내게 하는 것.
    """
    fake = FakeGemini(_answer())
    client = _client(overrides, fake)

    response = client.post(_PATH, json=_payload(**changes), headers=_AUTH)

    body = _assert_error(response, 400, "VALIDATION_ERROR")
    assert field in body["fieldErrors"][0]["field"]
    assert fake.calls == []


def test_깨진_JSON은_400이고_원문을_되돌리지_않는다(
    overrides: dict[Any, Any], caplog: pytest.LogCaptureFixture
) -> None:
    """JSON으로 읽을 수 없는 본문도 400이고 보낸 내용이 응답과 로그에 남지 않는다.

    막는 사고: 해석에 실패한 본문 속 원문이 새는 것.
    """
    caplog.set_level(logging.DEBUG)
    fake = FakeGemini(_answer())
    client = _client(overrides, fake)
    secret = "깨진-본문-속-가상-원문"

    response = client.post(
        _PATH,
        content=f'{{"text": "{secret}"'.encode(),
        headers={**_AUTH, "Content-Type": "application/json"},
    )

    _assert_error(response, 400, "VALIDATION_ERROR")
    assert secret not in response.text
    assert secret not in caplog.text
    assert fake.calls == []


# ── 모델 쪽 실패 (422, 503) ──


@pytest.mark.parametrize(
    "bad",
    [
        {"summary": ""},
        {"summary": "가" * 101},
        {"serious": "true"},
        {"serious": 0},
        {"category": "OTHER"},
    ],
    ids=["빈_요약", "101자_요약", "심각_문자열", "심각_숫자", "정의_밖_유형"],
)
def test_형식_실패_2번은_422(
    overrides: dict[Any, Any], bad: dict[str, Any]
) -> None:
    """모델 답이 2번 모두 형식에 맞지 않으면 422 EXTRACTION_FAILED이고 분류는 없다.

    막는 사고: 계약을 벗어난 요약·심각 여부·유형을 Spring이 저장하는 것.
    """
    fake = FakeGemini(_answer(**bad), _answer(**bad))
    client = _client(overrides, fake)

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    _assert_error(response, 422, "EXTRACTION_FAILED")
    assert len(fake.calls) == 2


def test_422의_응답과_로그에_원문과_모델_답이_없다(
    overrides: dict[Any, Any], caplog: pytest.LogCaptureFixture
) -> None:
    """형식 실패 때도 원문과, 원문을 옮겨 적었을 수 있는 모델 답은 남기지 않는다.

    막는 사고: 실패 원인을 남기려다 원문이나 모델 출력을 로그에 찍는 것.
    """
    caplog.set_level(logging.DEBUG)
    text = "형식-실패-때의-가상-원문"
    raw = "모델이-옮겨-적은-가상-문장"
    fake = FakeGemini(text_response(raw), text_response(raw))
    client = _client(overrides, fake)

    response = client.post(
        _PATH, json=_payload(complaintId="987654", text=text), headers=_AUTH
    )

    body = _assert_error(response, 422, "EXTRACTION_FAILED")
    for secret in (text, raw):
        assert secret not in response.text
        assert secret not in caplog.text
    _assert_failure_logged(caplog, body["requestId"], "ExtractionFailedError")


def test_모델_호출_실패는_503이고_원문이_남지_않는다(
    overrides: dict[Any, Any], caplog: pytest.LogCaptureFixture
) -> None:
    """호출이 실패하면 503이고, 예외 메시지에 섞인 원문은 응답과 로그에 남지 않는다.

    막는 사고: SDK 예외 메시지나 스택에 담긴 고충 원문이 로그로 새는 것.
    """
    caplog.set_level(logging.DEBUG)
    text = "통신-오류에-섞인-가상-원문"
    client = _client(overrides, FakeGemini(RuntimeError(text)))

    response = client.post(
        _PATH, json=_payload(complaintId="987654", text=text), headers=_AUTH
    )

    body = _assert_error(response, 503, "DEPENDENCY_UNAVAILABLE")
    assert text not in response.text
    assert text not in caplog.text
    _assert_failure_logged(caplog, body["requestId"], "RuntimeError")


def test_SDK_API_오류는_숫자_코드만_남긴다(
    overrides: dict[Any, Any], caplog: pytest.LogCaptureFixture
) -> None:
    """google.genai의 APIError도 503이고 로그에는 code만 남긴다 (검토 API와 같음).

    막는 사고: 한도 초과와 다른 오류를 구분하지 못하거나 오류 메시지가 로그에 남는 것.
    """
    caplog.set_level(logging.DEBUG)
    secret = "API-오류에-섞인-가상-원문"
    error = errors.APIError(429, {"error": {"message": secret, "status": secret}})
    client = _client(overrides, FakeGemini(error))

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    _assert_error(response, 503, "DEPENDENCY_UNAVAILABLE")
    assert "code=429" in caplog.text
    assert secret not in response.text
    assert secret not in caplog.text


def test_키가_없으면_503(
    overrides: dict[Any, Any], monkeypatch: pytest.MonkeyPatch
) -> None:
    """GEMINI_API_KEY가 없으면 503 DEPENDENCY_UNAVAILABLE이다.

    설정과 LLM 주입을 바꿔 끼우지 않고 실제 app.deps를 환경변수로만 설정한다.

    막는 사고: 키가 없는 서버가 500을 내거나 다른 환경변수의 키로 호출하는 것.
    """
    from app.main import app

    monkeypatch.setenv("SPRING_SERVICE_TOKEN", _TOKEN)
    monkeypatch.delenv("GOOGLE_API_KEY", raising=False)
    client = TestClient(app)

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    _assert_error(response, 503, "DEPENDENCY_UNAVAILABLE")
