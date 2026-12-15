"""검토 API(POST /internal/v1/reviews) 테스트.

부르는 쪽은 Spring이고 대상은 app.main의 엔드포인트, app.deps(설정·인증·LLM 주입),
app.errors(공통 오류 형식)다. 흐름은 다음과 같다.

    Spring → 토큰 확인 → 본문 검증 → run_review(nodes/reviewer.py) → ReviewResponse

검토 결과를 저장하는 것은 Spring(A107)의 일이라 여기서는 다루지 않는다. 검토 함수 자체의
동작(모델에 무엇을 보내는지 등)은 test_reviewer.py가 확인한다.

LLM은 tests/fakes.py의 FakeGemini로 대신한다. 네트워크를 호출하지 않는다.
app.dependency_overrides는 Depends로 주입받는 함수를 테스트용으로 바꿔 끼우는 사전이다
(Spring의 @MockitoBean과 비슷하다).

app 모듈은 함수 안에서 import한다. conftest의 설정 격리가 적용된 뒤에 읽고, 아직 없는
모듈이 있어도 파일 수집이 깨지지 않고 테스트마다 따로 실패하게 하기 위해서다.
"""

import logging
from collections.abc import Iterator
from typing import Any

import pytest
from fastapi.testclient import TestClient
from google.genai import errors

from tests.fakes import FakeGemini, text_response

_PATH = "/internal/v1/reviews"
# 테스트용 가짜 서비스 토큰. 실제 비밀값이 아니다
_TOKEN = "test-service-token"
_AUTH = {"Authorization": f"Bearer {_TOKEN}"}
_PASS = '{"passed": true, "failureReasons": []}'


def _payload(**overrides: Any) -> dict[str, Any]:
    """Spring이 보내는 모양(camelCase)의 검토 요청. 내용은 모두 가짜다.

    Args:
        **overrides: 바꿔 넣을 필드. 예: _payload(text="다른 초안")
    """
    base: dict[str, Any] = {
        "roomId": "7",
        "proposalId": "42",
        "proposalVersion": 1,
        "text": "회의 자료는 전날 저녁까지 올립니다.",
        "options": ["적용한다", "지금처럼 둔다"],
        "memberNames": ["감자", "고구마"],
        "evidence": ["최근 회의 4회 중 3회는 자료가 늦게 올라왔습니다."],
    }
    return {**base, **overrides}


# fixture는 테스트 앞뒤의 준비·정리 코드다. yield 앞이 준비, 뒤가 정리(@AfterEach)다
@pytest.fixture
def overrides() -> Iterator[dict[Any, Any]]:
    """앱의 dependency_overrides를 빌려주고 테스트가 끝나면 비운다.

    app은 모듈에 하나뿐이라 비우지 않으면 바꿔 끼운 가짜가 다음 테스트에 남는다.
    """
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


def _passing_fake() -> FakeGemini:
    """'통과'라고 답하는 가짜. 거절해야 할 요청이 모델까지 가면 calls에 남는다."""
    return FakeGemini(text_response(_PASS))


def _assert_error(response: Any, status: int, code: str) -> dict[str, Any]:
    """공통 오류 형식(API 명세 1절)을 확인하고 본문을 돌려준다.

    본문은 code, message, requestId, fieldErrors 네 개뿐이고(openapi의 Error),
    requestId는 응답 헤더 X-Request-Id와 같아야 한다.
    """
    assert response.status_code == status
    body = response.json()
    assert set(body) == {"code", "message", "requestId", "fieldErrors"}
    assert body["code"] == code
    assert body["message"]
    assert body["requestId"]
    assert body["requestId"] == response.headers["X-Request-Id"]
    assert isinstance(body["fieldErrors"], list)
    return body


# ── 정상 경로 ──


def test_통과_결과와_버전을_돌려준다(overrides: dict[Any, Any]) -> None:
    """검토를 통과하면 200과 판정, 모델 ID, 프롬프트 버전을 돌려준다.

    막는 사고: Spring이 검토 통과 기록을 남길 때 어떤 모델·프롬프트의 판정인지 모르는 것.
    """
    fake = _passing_fake()
    client = _client(overrides, fake)

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    assert response.status_code == 200
    assert response.json() == {
        "passed": True,
        "failureReasons": [],
        "modelId": "gemini-3.5-flash-lite",
        "promptVersion": "review.v1",
    }
    assert len(fake.calls) == 1


def test_실패_판정은_200과_사유로_돌려준다(overrides: dict[Any, Any]) -> None:
    """검토 실패는 오류가 아니라 정상 응답이며 passed=false와 사유를 싣는다.

    막는 사고: 실패 판정이 통과로 바뀌거나, 매니저가 다시 쓸 때 볼 사유가 사라지는 것.
    """
    fake = FakeGemini(
        text_response('{"passed": false, "failureReasons": ["TARGETING"]}')
    )
    client = _client(overrides, fake)

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    assert response.status_code == 200
    assert response.json()["passed"] is False
    assert response.json()["failureReasons"] == ["TARGETING"]


def test_모델_ID는_설정값을_따른다(overrides: dict[Any, Any]) -> None:
    """응답의 modelId는 설정의 model_id다. 모델 ID를 코드에 적지 않는다 (ai.md 7절).

    막는 사고: 모델을 바꿔도 응답에는 옛 모델 이름이 기록되는 것.
    """
    client = _client(overrides, _passing_fake(), model_id="test-model")

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    assert response.status_code == 200
    assert response.json()["modelId"] == "test-model"


def test_성공_로그에는_버전만_남고_내용은_없다(
    overrides: dict[Any, Any], caplog: pytest.LogCaptureFixture
) -> None:
    """성공하면 제안 ID, 모델, 프롬프트·스키마 버전을 로그에 남기고 내용은 남기지 않는다.

    막는 사고: 실행 기록이 없어 판정의 근거를 추적하지 못하거나, 초안·근거·닉네임이
    로그에 남는 것 (ai.md 6, 7절).
    """
    # caplog(pytest 내장)는 테스트 중에 남은 로그를 모은다
    caplog.set_level(logging.DEBUG)
    client = _client(overrides, _passing_fake())
    payload = _payload(
        proposalId="987654",
        text="로그에-남으면-안-되는-초안",
        options=["로그금지-선택지-가", "로그금지-선택지-나"],
        memberNames=["로그금지닉네임"],
        evidence=["로그에-남으면-안-되는-근거"],
    )

    response = client.post(_PATH, json=payload, headers=_AUTH)

    assert response.status_code == 200
    for expected in (
        "987654",
        "gemini-3.5-flash-lite",
        "review.v1",
        "review_result.v1",
    ):
        assert expected in caplog.text
    for secret in (
        payload["text"],
        *payload["options"],
        *payload["memberNames"],
        *payload["evidence"],
    ):
        assert secret not in caplog.text


# ── 인증 거절 (401) ──


# parametrize는 같은 테스트를 값만 바꿔 여러 번 돌린다 (JUnit의 @ParameterizedTest)
@pytest.mark.parametrize(
    "headers",
    [
        {},
        {"Authorization": "Bearer wrong"},
        {"Authorization": f"Basic {_TOKEN}"},
        {"Authorization": _TOKEN},
        # ASCII가 아닌 바이트. 문자열끼리 compare_digest하면 TypeError로 500이 난다
        {"Authorization": "Bearer 틀린토큰".encode()},
    ],
    ids=["헤더_없음", "틀린_토큰", "Basic_방식", "Bearer_없음", "ASCII_아닌_토큰"],
)
def test_토큰이_없거나_틀리면_401이고_모델을_부르지_않는다(
    overrides: dict[Any, Any], headers: dict[str, Any]
) -> None:
    """서비스 토큰이 없거나 틀리면 401 UNAUTHENTICATED이고 모델을 부르지 않는다.

    막는 사고: Spring이 아닌 호출자가 검토를 실행해 모델 사용량을 쓰는 것.
    """
    fake = _passing_fake()
    client = _client(overrides, fake)

    response = client.post(_PATH, json=_payload(), headers=headers)

    _assert_error(response, 401, "UNAUTHENTICATED")
    assert fake.calls == []


@pytest.mark.parametrize(
    "authorization",
    ["Bearer ", "Bearer", f"Bearer {_TOKEN}", "Bearer None"],
    ids=["빈_토큰", "값_없는_Bearer", "아무_토큰", "None_문자열"],
)
def test_서버에_토큰이_없으면_빈_토큰도_401(
    overrides: dict[Any, Any], authorization: str
) -> None:
    """SPRING_SERVICE_TOKEN을 설정하지 않은 서버는 어떤 토큰도 받지 않는다.

    막는 사고: 설정되지 않은 토큰을 빈 문자열로 보고 빈 토큰과 일치시켜 누구나 통과하는 것.
    """
    fake = _passing_fake()
    client = _client(overrides, fake, token=None)

    response = client.post(
        _PATH, json=_payload(), headers={"Authorization": authorization}
    )

    _assert_error(response, 401, "UNAUTHENTICATED")
    assert fake.calls == []


# ── 요청 본문 거절 (400) ──


def test_잘못된_본문은_400이고_내용을_되돌려주지_않는다(
    overrides: dict[Any, Any],
) -> None:
    """본문 오류는 400 VALIDATION_ERROR이고 fieldErrors에 필드를 적되 값은 되돌리지 않는다.

    막는 사고: FastAPI 기본 오류 응답(422, input에 보낸 값 포함)이 그대로 나가 초안이
    응답과 호출자 로그에 남는 것.
    """
    fake = _passing_fake()
    client = _client(overrides, fake)
    payload = _payload(
        text="되돌아오면-안-되는-초안",
        options=["되돌아오면-안-되는-선택지"],  # 1개라서 거절
        memberNames=["되돌리면안됨닉네임"],
        evidence=["되돌아오면-안-되는-근거"],
    )

    response = client.post(_PATH, json=payload, headers=_AUTH)

    body = _assert_error(response, 400, "VALIDATION_ERROR")
    assert set(body["fieldErrors"][0]) == {"field", "reason"}
    assert "options" in body["fieldErrors"][0]["field"]
    for secret in (
        payload["text"],
        *payload["options"],
        *payload["memberNames"],
        *payload["evidence"],
    ):
        assert secret not in response.text
    assert fake.calls == []


@pytest.mark.parametrize(
    ("changes", "field"),
    [
        ({"text": "   "}, "text"),
        ({"text": "\n\t "}, "text"),
        ({"evidence": ["   "]}, "evidence"),
        ({"evidence": ["근거가 있습니다.", " \n "]}, "evidence"),
        ({"memberNames": ["   "]}, "memberNames"),
        ({"memberNames": ["감자", "\t"]}, "memberNames"),
        ({"options": ["적용한다", "   "]}, "options"),
    ],
    ids=[
        "초안_공백",
        "초안_개행과_탭",
        "근거_공백",
        "근거_둘째_항목_공백",
        "닉네임_공백",
        "닉네임_둘째_항목_탭",
        "선택지_공백",
    ],
)
def test_공백만_있는_글은_400(
    overrides: dict[Any, Any], changes: dict[str, Any], field: str
) -> None:
    """text와 options, evidence, memberNames 항목이 공백만 있으면 400이다.

    막는 사고: 내용 없는 초안·근거·닉네임으로 검토해 통과 기록이 남는 것.
    """
    fake = _passing_fake()
    client = _client(overrides, fake)

    response = client.post(_PATH, json=_payload(**changes), headers=_AUTH)

    body = _assert_error(response, 400, "VALIDATION_ERROR")
    assert field in body["fieldErrors"][0]["field"]
    assert fake.calls == []


def test_버전이_문자열이면_400(overrides: dict[Any, Any]) -> None:
    """proposalVersion은 정수만 받는다. 문자열 "1"은 400이다.

    막는 사고: 계약과 다른 타입을 조용히 바꿔 받아 호출자의 버그가 드러나지 않는 것.
    """
    fake = _passing_fake()
    client = _client(overrides, fake)

    response = client.post(
        _PATH, json=_payload(proposalVersion="1"), headers=_AUTH
    )

    body = _assert_error(response, 400, "VALIDATION_ERROR")
    assert "proposalVersion" in body["fieldErrors"][0]["field"]
    assert fake.calls == []


def test_깨진_JSON은_400이고_내용을_되돌려주지_않는다(
    overrides: dict[Any, Any],
) -> None:
    """JSON으로 읽을 수 없는 본문도 같은 형식의 400이고 보낸 내용을 되돌리지 않는다.

    막는 사고: 해석에 실패한 본문이 오류 응답에 실려 나가는 것.
    """
    fake = _passing_fake()
    client = _client(overrides, fake)
    secret = "깨진-본문-속-초안"

    response = client.post(
        _PATH,
        content=f'{{"text": "{secret}"'.encode(),
        headers={**_AUTH, "Content-Type": "application/json"},
    )

    _assert_error(response, 400, "VALIDATION_ERROR")
    assert secret not in response.text
    assert fake.calls == []


# ── 모델 쪽 실패 (422, 503) ──


def test_형식_실패_2번은_422(overrides: dict[Any, Any]) -> None:
    """모델 답이 2번 모두 형식에 맞지 않으면 422 EXTRACTION_FAILED이고 판정은 없다.

    막는 사고: 읽지 못한 답을 통과나 실패 판정으로 지어내 Spring이 기록하는 것.
    """
    fake = FakeGemini(text_response("통과입니다"), text_response("통과입니다"))
    client = _client(overrides, fake)

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    body = _assert_error(response, 422, "EXTRACTION_FAILED")
    assert "passed" not in body
    assert len(fake.calls) == 2


def test_모델_호출_실패는_503이고_원문이_남지_않는다(
    overrides: dict[Any, Any], caplog: pytest.LogCaptureFixture
) -> None:
    """모델 호출이 실패하면 503이고, 예외 메시지에 섞인 입력은 응답과 로그에 남지 않는다.

    로그에는 proposalId와 예외 클래스 이름만 남긴다.

    막는 사고: SDK 예외 메시지나 스택에 담긴 초안이 로그로 새는 것.
    """
    caplog.set_level(logging.DEBUG)
    text = "통신-오류-메시지에-섞인-초안"
    fake = FakeGemini(RuntimeError(text))
    client = _client(overrides, fake)

    response = client.post(
        _PATH, json=_payload(proposalId="987654", text=text), headers=_AUTH
    )

    _assert_error(response, 503, "DEPENDENCY_UNAVAILABLE")
    assert text not in response.text
    # caplog.text에는 예외 스택을 함께 남긴 로그의 스택 내용도 들어간다
    assert text not in caplog.text
    assert "987654" in caplog.text
    assert "RuntimeError" in caplog.text


def test_키가_없으면_503(
    overrides: dict[Any, Any], monkeypatch: pytest.MonkeyPatch
) -> None:
    """GEMINI_API_KEY가 없으면 503 DEPENDENCY_UNAVAILABLE이다. 서버는 뜬다.

    설정과 LLM 주입을 바꿔 끼우지 않고 실제 app.deps를 환경변수로만 설정해 확인한다.
    overrides 픽스처는 비우는 용도로만 받는다.

    막는 사고: 키가 없는 서버가 500을 내거나 시작하지 못하는 것.
    """
    from app.main import app

    monkeypatch.setenv("SPRING_SERVICE_TOKEN", _TOKEN)
    # SDK는 GEMINI_API_KEY가 없으면 GOOGLE_API_KEY를 읽는다. 개발자 PC의 키로
    # 실제 호출이 나가지 않도록 지운다
    monkeypatch.delenv("GOOGLE_API_KEY", raising=False)
    client = TestClient(app)

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    _assert_error(response, 503, "DEPENDENCY_UNAVAILABLE")


# ── 그 밖의 오류도 공통 형식 ──


@pytest.mark.parametrize(
    ("method", "path", "status", "code"),
    [
        ("GET", "/internal/v1/no-such-path", 404, "RESOURCE_NOT_FOUND"),
        ("GET", _PATH, 405, "VALIDATION_ERROR"),
    ],
    ids=["없는_주소", "허용하지_않는_메서드"],
)
def test_없는_주소와_메서드도_공통_형식이다(
    overrides: dict[Any, Any], method: str, path: str, status: int, code: str
) -> None:
    """404와 405도 공통 오류 본문과 X-Request-Id를 갖는다.

    막는 사고: 프레임워크 기본 형식({"detail": ...})이 섞여 호출자가 코드를 읽지 못하는 것.
    """
    client = _client(overrides, _passing_fake())

    response = client.request(method, path, headers=_AUTH)

    _assert_error(response, status, code)
    if status == 405:
        # 허용되는 메서드를 알려 주는 표준 헤더는 유지한다
        assert response.headers["Allow"] == "POST"


def test_읽을_수_없는_바이트_본문은_400_공통_형식이다(
    overrides: dict[Any, Any],
) -> None:
    """UTF-8이 아닌 본문(FastAPI의 본문 해석 400)도 공통 형식이다.

    막는 사고: 이 경로만 기본 형식으로 나가는 것.
    """
    fake = _passing_fake()
    client = _client(overrides, fake)

    response = client.post(
        _PATH,
        content=b'{"text": "\xff\xfe"}',
        headers={**_AUTH, "Content-Type": "application/json"},
    )

    _assert_error(response, 400, "VALIDATION_ERROR")
    assert fake.calls == []


def test_처리하지_않은_오류는_500이고_클래스_이름만_남는다(
    overrides: dict[Any, Any], caplog: pytest.LogCaptureFixture
) -> None:
    """예상하지 못한 예외는 500 INTERNAL_ERROR이고 예외 메시지는 어디에도 남지 않는다.

    TestClient는 앱 밖으로 나온 예외를 다시 던지므로, 이 테스트가 통과하면 uvicorn이
    스택을 찍을 일도 없다.

    막는 사고: 예외 메시지에 섞인 초안이 서버의 스택 로그로 새는 것.
    """
    caplog.set_level(logging.DEBUG)
    secret = "예외-메시지에-섞인-초안"
    client = _client(overrides, _passing_fake())
    from app.deps import get_llm_client

    def _broken() -> None:
        raise LookupError(secret)

    overrides[get_llm_client] = _broken

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    body = _assert_error(response, 500, "INTERNAL_ERROR")
    assert secret not in response.text
    assert secret not in caplog.text
    assert "LookupError" in caplog.text
    assert body["requestId"] in caplog.text


def test_정의하지_않은_필드는_키_이름을_되돌려주지_않는다(
    overrides: dict[Any, Any],
) -> None:
    """extra_forbidden 오류의 field는 "body"다.

    막는 사고: 키 이름 자리에 들어온 내용이 오류 응답에 실려 나가는 것.
    """
    client = _client(overrides, _passing_fake())
    secret = "키-이름에-담긴-내용"

    response = client.post(_PATH, json=_payload(**{secret: 1}), headers=_AUTH)

    body = _assert_error(response, 400, "VALIDATION_ERROR")
    assert [item["field"] for item in body["fieldErrors"]] == ["body"]
    assert secret not in response.text


# ── 검토 실패 로그 ──


def _review_failed_log(caplog: pytest.LogCaptureFixture) -> str:
    """review_failed로 시작하는 로그 한 줄을 꺼낸다."""
    lines = [
        record.getMessage()
        for record in caplog.records
        if record.getMessage().startswith("review_failed")
    ]
    assert len(lines) == 1
    return lines[0]


@pytest.mark.parametrize(
    ("results", "status"),
    [
        ([text_response("통과입니다"), text_response("통과입니다")], 422),
        ([RuntimeError("x")], 503),
    ],
    ids=["형식_실패", "호출_실패"],
)
def test_실패_로그와_응답의_요청_ID가_같다(
    overrides: dict[Any, Any],
    caplog: pytest.LogCaptureFixture,
    results: list[Any],
    status: int,
) -> None:
    """review_failed 로그의 requestId는 응답의 requestId와 같다.

    막는 사고: 응답의 번호로 로그를 찾아도 어느 제안이 왜 실패했는지 알 수 없는 것.
    """
    caplog.set_level(logging.INFO)
    client = _client(overrides, FakeGemini(*results))

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    assert response.status_code == status
    assert f"requestId={response.json()['requestId']}" in _review_failed_log(caplog)


def test_SDK_API_오류는_숫자_코드만_덧붙여_남긴다(
    overrides: dict[Any, Any], caplog: pytest.LogCaptureFixture
) -> None:
    """google.genai의 APIError면 로그에 code를 남기되 메시지는 남기지 않는다.

    막는 사고: 한도 초과(429)와 키 오류(400)를 구분하지 못하거나, 오류 메시지에 섞인
    입력이 로그에 남는 것.
    """
    caplog.set_level(logging.DEBUG)
    secret = "API-오류-메시지에-섞인-초안"
    error = errors.APIError(429, {"error": {"message": secret, "status": secret}})
    client = _client(overrides, FakeGemini(error))

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    _assert_error(response, 503, "DEPENDENCY_UNAVAILABLE")
    assert "code=429" in _review_failed_log(caplog)
    assert secret not in caplog.text


# ── 실행 설정 ──


async def test_genai_클라이언트는_키별로_한_번만_만든다(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """같은 키로는 SDK 객체를 다시 만들지 않고, 키가 다르면 새로 만든다.

    막는 사고: 요청마다 SDK 객체를 만들어 연결이 닫히지 않고 쌓이는 것.
    """
    from app import deps
    from app.config import Settings

    created: list[str] = []
    timeouts: list[int | None] = []

    def _fake_client(*, api_key: str, http_options: Any) -> FakeGemini:
        created.append(api_key)
        timeouts.append(http_options.timeout)
        return FakeGemini()

    monkeypatch.setattr(deps.genai, "Client", _fake_client)
    # 앞선 테스트가 채운 캐시가 결과를 바꾸지 않게 비운다
    deps._genai_client.cache_clear()

    for key in ("fake-key-a", "fake-key-a", "fake-key-b"):
        await deps.get_llm_client(Settings(gemini_api_key=key))
    deps._genai_client.cache_clear()

    assert created == ["fake-key-a", "fake-key-b"]
    # 30초(ms). 없으면 응답 없는 호출이 끝나지 않는다
    assert timeouts == [30000, 30000]


def test_app_로거만_INFO_기록을_출력한다() -> None:
    """app 로거는 INFO를 출력할 핸들러를 갖고, 루트 로거는 바꾸지 않는다.

    caplog는 핸들러를 직접 붙이므로 설정이 없어도 통과한다. 그래서 설정 자체를 본다.

    막는 사고: uvicorn으로 띄우면 성공 기록(모델·프롬프트 버전)이 어디에도 남지 않는 것.
    """
    import app.main  # noqa: F401  설정은 import할 때 적용된다

    app_logger = logging.getLogger("app")

    assert app_logger.level == logging.INFO
    assert app_logger.handlers
    # 다른 라이브러리는 건드리지 않는다. 예외는 httpx뿐이다. httpx는 요청 URL 전체를 INFO로
    # 남겨 녹음 presigned URL의 서명이 로그에 새므로 WARNING으로 올린다 (#81)
    assert logging.getLogger("httpx").level == logging.WARNING
    assert logging.getLogger("google").level == logging.NOTSET


# ── 요청 ID ──


def test_오류에_requestId와_헤더가_있다(overrides: dict[Any, Any]) -> None:
    """오류 본문의 requestId는 응답 헤더 X-Request-Id와 같고 요청마다 다르다.

    막는 사고: 고정된 값을 써서 장애가 난 요청을 로그에서 찾지 못하는 것.
    """
    client = _client(overrides, _passing_fake())

    first = client.post(_PATH, json=_payload())
    second = client.post(_PATH, json=_payload())

    first_body = _assert_error(first, 401, "UNAUTHENTICATED")
    second_body = _assert_error(second, 401, "UNAUTHENTICATED")
    assert first_body["requestId"] != second_body["requestId"]
