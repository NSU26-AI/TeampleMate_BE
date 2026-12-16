"""팀 매니저 실행 API(POST /internal/v1/runs) 테스트.

부르는 쪽은 Spring(agentrun)이고 대상은 app.main의 엔드포인트와 app.deps의 주입 함수
(get_llm_client, get_tool_client, get_checkpointer, get_thread_locks)다. 흐름은 다음과 같다.

    Spring → 토큰 확인 → 본문 검증(schemas/run.py) → run_team_manager(nodes/team_manager.py)
        → RunResponse {stopReason, modelId, promptVersion}

실행 안쪽의 동작(허용 도구, 한도, context 필터, thread 직렬화)은 test_team_manager_node.py와
test_graph.py가 이미 확인한다. 여기서는 HTTP 경계만 고정한다: 인증, 오류 코드 매핑, 응답 모양,
그리고 요청의 context 값(팀원이 쓴 답장 글)이 응답과 로그로 새지 않는 것.

LLM, Spring 도구 API, 체크포인터는 모두 가짜다. 네트워크와 DB를 쓰지 않는다.
app.dependency_overrides는 Depends로 받는 함수를 테스트용으로 바꿔 끼우는 사전이다
(Spring의 @MockitoBean과 비슷하다).

app 모듈은 함수 안에서 import한다. conftest의 설정 격리가 적용된 뒤에 읽고, 아직 없는
모듈이 있어도 파일 수집이 깨지지 않고 테스트마다 따로 실패하게 하기 위해서다.
"""

import asyncio
import copy
import logging
from collections.abc import Iterator
from typing import Any

import pytest
from fastapi.testclient import TestClient
from google.genai import errors
from langgraph.checkpoint.memory import InMemorySaver

_PATH = "/internal/v1/runs"
# 테스트용 가짜 서비스 토큰. 실제 비밀값이 아니다
_TOKEN = "test-service-token"
_AUTH = {"Authorization": f"Bearer {_TOKEN}"}
# 로그와 응답에 나오면 안 되는 팀원의 답장 글. 다른 값과 겹치지 않는 문장으로 둔다
_SECRET_REPLY = "로그에-남으면-안-되는-팀원-답장"
_REPLY_ARGS = {"replyMessageId": "55", "classification": "DONE"}
_LIST_RISKY = ("list_risky_tasks", {})

# 요청 본문 검증 실패의 상태 코드. 이 서버의 공통 처리기(errors.py)와 기존 검토·분류 API는
# 400 VALIDATION_ERROR다. 지시서는 "422"라고 적었으나 문서끼리 달라 보고 대상이다(보고서 참고)
_VALIDATION_STATUS = 400
_VALIDATION_CODE = "VALIDATION_ERROR"


def _payload(**overrides: Any) -> dict[str, Any]:
    """Spring이 보내는 모양(camelCase)의 REPLY 실행 요청. 내용은 모두 가짜다.

    Args:
        **overrides: 바꿔 넣을 필드. 예: _payload(trigger="HOURLY")
    """
    base: dict[str, Any] = {
        "runId": "987654",
        "roomId": "7",
        "trigger": "REPLY",
        "triggerKey": "reply:55",
        "visibility": "TEAM",
        "privateMemberId": None,
        "threadId": "room:7",
        "context": {
            "replyMessageId": "55",
            "replyText": _SECRET_REPLY,
            "memberId": "3",
        },
    }
    return {**base, **overrides}


class FakeLLM:
    """LLMClient.choose_tool의 대역. 정한 순서대로 도구를 고르고 호출을 기록한다.

    picks의 None은 "더 할 일 없음"이다. failure를 주면 첫 호출에서 그 예외를 던진다.
    """

    def __init__(
        self,
        *picks: tuple[str, dict[str, Any]] | None,
        repeat: tuple[str, dict[str, Any]] | None = None,
        failure: Exception | None = None,
        delay: float = 0.0,
    ) -> None:
        self._picks = list(picks)
        self._repeat = repeat
        self._failure = failure
        self._delay = delay
        self._no = 0
        self.calls: list[dict[str, Any]] = []
        self.running = 0
        self.max_running = 0

    async def choose_tool(
        self, *, instructions: str, input_items: list[dict[str, Any]], tools: list[Any]
    ) -> Any:
        from app.tools.spec import ToolCall, ToolChoice

        assert len(self.calls) < 30, "끝나지 않고 계속 판단합니다"
        self.calls.append(
            {
                "instructions": instructions,
                "input_items": copy.deepcopy(input_items),
                "tool_names": [t.name for t in tools],
            }
        )
        if self._failure is not None:
            raise self._failure
        self.running += 1
        self.max_running = max(self.max_running, self.running)
        if self._delay:
            await asyncio.sleep(self._delay)
        self.running -= 1
        pick = self._picks.pop(0) if self._picks else self._repeat
        self._no += 1
        if pick is None:
            return ToolChoice(
                call=None, output_items=[{"role": "model", "parts": [{"text": "끝"}]}]
            )
        name, args = pick
        call_id = f"call_{self._no}"
        return ToolChoice(
            call=ToolCall(name=name, args=copy.deepcopy(args), call_id=call_id),
            output_items=[
                {
                    "role": "model",
                    "parts": [
                        {"function_call": {"id": call_id, "name": name, "args": copy.deepcopy(args)}}
                    ],
                }
            ],
        )


class FakeToolClient:
    """SpringToolClient.call_tool의 대역. 호출을 기록하고 {"ok": True}를 돌려준다."""

    def __init__(self) -> None:
        self.calls: list[dict[str, Any]] = []

    async def call_tool(
        self,
        name: str,
        payload: dict[str, Any],
        *,
        run_id: str,
        room_id: str,
        step: int,
        is_write: bool,
    ) -> Any:
        self.calls.append(
            {"name": name, "payload": copy.deepcopy(payload), "run_id": run_id,
             "room_id": room_id, "step": step, "is_write": is_write}
        )
        return {"ok": True}


# fixture는 테스트 앞뒤의 준비·정리 코드다. yield 앞이 준비, 뒤가 정리(@AfterEach)다
@pytest.fixture
def overrides() -> Iterator[dict[Any, Any]]:
    """앱의 dependency_overrides를 빌려주고 테스트가 끝나면 비운다."""
    from app.main import app

    yield app.dependency_overrides
    app.dependency_overrides.clear()


def _wire(
    overrides: dict[Any, Any],
    llm: FakeLLM,
    tool: FakeToolClient,
    *,
    token: str | None = _TOKEN,
    **settings_values: Any,
) -> None:
    """설정, LLM, Spring 클라이언트, 체크포인터를 가짜로 바꿔 끼운다.

    Args:
        overrides: overrides 픽스처
        llm: 모델 대역
        tool: Spring 도구 API 대역
        token: 서버에 설정된 서비스 토큰. None이면 설정하지 않은 서버
        **settings_values: 그 밖의 설정값. 예: model_id="..."
    """
    from app.config import Settings
    from app.deps import get_checkpointer, get_llm_client, get_settings, get_tool_client

    settings = Settings(spring_service_token=token, **settings_values)
    saver = InMemorySaver()
    overrides[get_settings] = lambda: settings
    overrides[get_llm_client] = lambda: llm
    overrides[get_tool_client] = lambda: tool
    overrides[get_checkpointer] = lambda: saver


def _client(
    overrides: dict[Any, Any],
    llm: FakeLLM | None = None,
    tool: FakeToolClient | None = None,
    **settings_values: Any,
) -> tuple[TestClient, FakeLLM, FakeToolClient]:
    """가짜를 끼운 테스트 클라이언트와 가짜들을 돌려준다.

    TestClient를 with 없이 쓰므로 앱 시작(lifespan)은 실행되지 않는다. 체크포인터는
    get_checkpointer 오버라이드가 대신한다.
    """
    from app.main import app

    llm = llm if llm is not None else FakeLLM(("save_reply_class", _REPLY_ARGS))
    tool = tool if tool is not None else FakeToolClient()
    _wire(overrides, llm, tool, **settings_values)
    return TestClient(app), llm, tool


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


def _assert_nothing_called(llm: FakeLLM, tool: FakeToolClient) -> None:
    """거절된 요청이 모델이나 Spring까지 가지 않았음을 확인한다."""
    assert llm.calls == []
    assert tool.calls == []


# ── 정상 경로 ──


def test_REPLY_요청은_가짜_모델과_Spring으로_200_COMPLETED(overrides: dict[Any, Any]) -> None:
    """REPLY 요청이 모델의 도구 선택 → Spring 호출 → 200 COMPLETED로 이어진다.

    응답은 stopReason, modelId, promptVersion 세 필드뿐이다(모델 ID는 설정값, 프롬프트는
    team_manager.v5). Spring에는 요청의 runId와 roomId로 step=1 쓰기를 보낸다.

    막는 사고: 요청이 그래프에 연결되지 않아 도구가 호출되지 않거나, 실행 기록에 필요한
    모델·프롬프트 버전이 응답에서 빠지는 것.
    """
    client, llm, tool = _client(overrides)

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    assert response.status_code == 200
    assert response.json() == {
        "stopReason": "COMPLETED",
        "modelId": "gemini-3.5-flash-lite",
        "promptVersion": "team_manager.v5",
    }
    assert tool.calls == [
        {"name": "save_reply_class", "payload": _REPLY_ARGS, "run_id": "987654",
         "room_id": "7", "step": 1, "is_write": True}
    ]
    assert len(llm.calls) == 2  # 도구를 고르고, 결과를 본 뒤 끝낸다


def test_MINUTES_READY_요청은_200_COMPLETED(overrides: dict[Any, Any]) -> None:
    """회의 정리 후 트리거는 지원하는 실행이다. context.taskIds가 모델 입력까지 전달된다(#85).

    막는 사고: Spring이 만든 MINUTES_READY 실행이 422로 거절되어 담당 제안이 생기지 않는 것.
    """
    client, llm, tool = _client(overrides, FakeLLM(("rank_assignees", {"taskId": "12"})))

    response = client.post(
        _PATH,
        json=_payload(trigger="MINUTES_READY", triggerKey="30:1", context={"taskIds": "12"}),
        headers=_AUTH,
    )

    assert response.status_code == 200
    assert response.json() == {
        "stopReason": "COMPLETED",
        "modelId": "gemini-3.5-flash-lite",
        "promptVersion": "team_manager.v5",
    }
    assert "taskIds: 12" in llm.calls[0]["input_items"][0]["parts"][0]["text"]
    assert [c["name"] for c in tool.calls] == ["rank_assignees"]


def test_응답은_세_필드뿐이다(overrides: dict[Any, Any]) -> None:
    """응답 본문의 키는 stopReason, modelId, promptVersion 셋이고 camelCase다.

    막는 사고: 요청의 context나 도구 결과, 상태 전체가 응답에 실려 나가는 것.
    """
    client, _, _ = _client(overrides)

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    assert response.status_code == 200
    assert set(response.json()) == {"stopReason", "modelId", "promptVersion"}


def test_모델_ID는_설정값을_따른다(overrides: dict[Any, Any]) -> None:
    """응답의 modelId는 설정의 model_id다. 모델 ID를 코드에 적지 않는다 (ai.md 7절)."""
    client, _, _ = _client(overrides, model_id="test-model")

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    assert response.status_code == 200
    assert response.json()["modelId"] == "test-model"


def test_ASSIGNMENT_REJECTED도_지원한다(overrides: dict[Any, Any]) -> None:
    """지원 트리거 셋(HOURLY, REPLY, ASSIGNMENT_REJECTED) 중 담당 제안 거절도 200이다.

    막는 사고: 허용표에는 있는데 API가 REPLY만 받도록 좁혀져 재배분 흐름이 막히는 것.
    """
    client, llm, _ = _client(overrides, FakeLLM(None))

    response = client.post(
        _PATH,
        json=_payload(trigger="ASSIGNMENT_REJECTED", triggerKey="rejected:12", context={"taskId": "12"}),
        headers=_AUTH,
    )

    assert response.status_code == 200
    assert response.json()["stopReason"] == "COMPLETED"
    assert "save_reply_class" not in llm.calls[0]["tool_names"]


def test_한도_종료도_200이고_stopReason에_이유가_담긴다(overrides: dict[Any, Any]) -> None:
    """도구 8회 한도를 넘겨 끝난 실행은 오류가 아니라 200 TOOL_BUDGET_EXCEEDED다.

    막는 사고: 한도 종료를 5xx로 알려 Spring이 정상 종료를 장애로 기록하고 재시도하는 것
    (CLAUDE.md 7절: 한도를 넘으면 루프를 끝낸다).
    """
    client, _, tool = _client(overrides, FakeLLM(repeat=_LIST_RISKY))

    response = client.post(
        _PATH,
        json=_payload(trigger="HOURLY", triggerKey="hourly:2026-12-14T10", context={}),
        headers=_AUTH,
    )

    assert response.status_code == 200
    assert response.json()["stopReason"] == "TOOL_BUDGET_EXCEEDED"
    assert len(tool.calls) == 8


# ── 인증 ──


@pytest.mark.parametrize(
    "headers",
    [{}, {"Authorization": "Bearer wrong"}, {"Authorization": f"Basic {_TOKEN}"}],
    ids=["헤더_없음", "틀린_토큰", "Basic_방식"],
)
def test_토큰이_없거나_틀리면_401이고_아무것도_부르지_않는다(
    overrides: dict[Any, Any], headers: dict[str, str]
) -> None:
    """서비스 토큰이 없거나 틀리면 401 UNAUTHENTICATED이고 모델과 Spring을 부르지 않는다.

    막는 사고: Spring이 아닌 호출자가 실행을 시작해 모델 사용량을 쓰거나 팀에 메시지를
    보내게 하는 것.
    """
    client, llm, tool = _client(overrides)

    response = client.post(_PATH, json=_payload(), headers=headers)

    _assert_error(response, 401, "UNAUTHENTICATED")
    _assert_nothing_called(llm, tool)


def test_서버에_토큰이_없으면_401(overrides: dict[Any, Any]) -> None:
    """SPRING_SERVICE_TOKEN을 설정하지 않은 서버는 빈 토큰도 받지 않는다."""
    client, llm, tool = _client(overrides, token=None)

    response = client.post(_PATH, json=_payload(), headers={"Authorization": "Bearer "})

    _assert_error(response, 401, "UNAUTHENTICATED")
    _assert_nothing_called(llm, tool)


# ── 지원하지 않는 실행 (422 UNSUPPORTED_TRIGGER) ──


@pytest.mark.parametrize("trigger", ["VOTE_CLOSED", "NOPE"], ids=["미지원_트리거", "모르는_트리거"])
def test_지원하지_않거나_모르는_트리거는_422_UNSUPPORTED_TRIGGER(
    overrides: dict[Any, Any], trigger: str
) -> None:
    """VOTE_CLOSED(이번 범위 밖)와 허용표에 없는 트리거는 422 UNSUPPORTED_TRIGGER다.

    막는 사고: 허용 도구가 없는 실행이 빈 도구로 조용히 돌거나 500으로 나가는 것.
    모델과 Spring은 부르지 않는다.
    """
    client, llm, tool = _client(overrides)

    response = client.post(_PATH, json=_payload(trigger=trigger), headers=_AUTH)

    _assert_error(response, 422, "UNSUPPORTED_TRIGGER")
    _assert_nothing_called(llm, tool)


def test_PRIVATE_실행은_422_UNSUPPORTED_TRIGGER(overrides: dict[Any, Any]) -> None:
    """고충(PRIVATE) 실행은 이번 범위 밖이라 422 UNSUPPORTED_TRIGGER이고 아무것도 부르지 않는다.

    막는 사고: 1:1 고충 실행이 팀 매니저로 흘러 원문이 프롬프트와 팀 도구에 닿는 것.
    """
    client, llm, tool = _client(overrides)

    response = client.post(
        _PATH,
        json=_payload(visibility="PRIVATE", privateMemberId="3", threadId="room:7:private:3"),
        headers=_AUTH,
    )

    _assert_error(response, 422, "UNSUPPORTED_TRIGGER")
    _assert_nothing_called(llm, tool)


# ── 요청 본문 검증 ──


def test_알_수_없는_필드는_거절하고_아무것도_부르지_않는다(overrides: dict[Any, Any]) -> None:
    """정해지지 않은 필드(예: complaintText)가 오면 본문 검증에서 거절한다.

    상태 코드는 이 서버의 공통 검증 오류(_VALIDATION_STATUS)를 따른다.

    막는 사고: 고충 원문 같은 필드가 조용히 통과해 프롬프트로 들어가는 것.
    """
    client, llm, tool = _client(overrides)

    response = client.post(
        _PATH, json=_payload(complaintText="원문-비밀-내용"), headers=_AUTH
    )

    _assert_error(response, _VALIDATION_STATUS, _VALIDATION_CODE)
    assert "원문-비밀-내용" not in response.text
    _assert_nothing_called(llm, tool)


def test_threadId가_방과_맞지_않으면_거절한다(overrides: dict[Any, Any]) -> None:
    """roomId=7인데 threadId가 room:8이면 거절하고 아무것도 부르지 않는다.

    막는 사고: 다른 방의 체크포인트에 이 방의 실행이 섞이는 것.
    """
    client, llm, tool = _client(overrides)

    response = client.post(_PATH, json=_payload(threadId="room:8"), headers=_AUTH)

    _assert_error(response, _VALIDATION_STATUS, _VALIDATION_CODE)
    _assert_nothing_called(llm, tool)


@pytest.mark.parametrize(
    "changes",
    [{"unknownField": "x"}, {"threadId": "room:8"}, {"runId": "abc"}],
    ids=["알_수_없는_필드", "threadId_불일치", "runId_형식_오류"],
)
def test_검증_실패_응답과_로그에_context_값이_없다(
    overrides: dict[Any, Any], caplog: pytest.LogCaptureFixture, changes: dict[str, Any]
) -> None:
    """검증에 실패해도 요청의 replyText(팀원 답장 글)는 응답과 로그에 나타나지 않는다.

    FastAPI 기본 422 응답은 input에 보낸 값을 되돌려 주므로, errors.py의 처리기가 이를 막는지
    확인한다.

    막는 사고: 오류 응답이나 호출자·서버 로그에 팀원이 쓴 글이 남는 것 (ai.md 6절).
    """
    caplog.set_level(logging.DEBUG)
    client, llm, tool = _client(overrides)

    response = client.post(_PATH, json=_payload(**changes), headers=_AUTH)

    assert response.status_code in (400, 422)
    assert _SECRET_REPLY not in response.text
    assert _SECRET_REPLY not in caplog.text
    _assert_nothing_called(llm, tool)


# ── 모델 쪽 실패 (422 EXTRACTION_FAILED, 503) ──


def test_모델_형식_오류_2회는_422_EXTRACTION_FAILED(overrides: dict[Any, Any]) -> None:
    """모델 답이 두 번 모두 형식에 맞지 않으면(ExtractionFailedError) 422 EXTRACTION_FAILED다.

    막는 사고: 읽지 못한 답을 정상 종료로 알리거나 500으로 알려 Spring이 이유를 모르는 것.
    Spring은 도구를 하나도 부르지 않는다.
    """
    from app.llm.client import ExtractionFailedError

    client, _, tool = _client(overrides, FakeLLM(failure=ExtractionFailedError()))

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    _assert_error(response, 422, "EXTRACTION_FAILED")
    assert tool.calls == []


@pytest.mark.parametrize(
    "failure",
    [
        errors.APIError(429, {"error": {"message": _SECRET_REPLY, "status": _SECRET_REPLY}}),
    ],
    # 임의의 RuntimeError는 500이다(아래 매핑 테스트)
    ids=["SDK_API_오류"],
)
def test_모델_호출_실패는_503이고_원문이_남지_않는다(
    overrides: dict[Any, Any], caplog: pytest.LogCaptureFixture, failure: Exception
) -> None:
    """모델 호출이 실패하면 503 DEPENDENCY_UNAVAILABLE이다. 예외 메시지에 섞인 입력은
    응답과 로그에 남지 않고, 로그에는 runId와 예외 클래스 이름만 남는다.

    막는 사고: SDK 예외 메시지나 스택에 담긴 팀원 답장 글이 로그로 새는 것.
    """
    caplog.set_level(logging.DEBUG)
    client, _, _ = _client(overrides, FakeLLM(failure=failure))

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    _assert_error(response, 503, "DEPENDENCY_UNAVAILABLE")
    assert _SECRET_REPLY not in response.text
    assert _SECRET_REPLY not in caplog.text
    assert "987654" in caplog.text
    assert type(failure).__name__ in caplog.text


async def test_LLM_클라이언트는_요청마다_새로_만든다(monkeypatch: pytest.MonkeyPatch) -> None:
    """429·503 재시도 1회 상한은 LLMClient 객체에 둔다. 객체를 공유하면 서버 전체에서 1회가 된다."""
    from app import deps
    from app.config import Settings

    monkeypatch.setattr(deps, "_genai_client", lambda api_key: object())
    settings = Settings(gemini_api_key="test-key")

    assert await deps.get_llm_client(settings) is not await deps.get_llm_client(settings)


def test_SDK_자체_재시도는_설정하지_않는다(monkeypatch: pytest.MonkeyPatch) -> None:
    """retry_options를 주면 SDK가 429·503을 스스로 다시 불러 LLMClient의 재시도와 겹친다."""
    from app import deps

    created: dict[str, Any] = {}
    monkeypatch.setattr(deps.genai, "Client", lambda **kwargs: created.update(kwargs))

    # __wrapped__: lru_cache를 거치지 않고 원래 함수를 부른다
    deps._genai_client.__wrapped__("test-key")

    assert created["http_options"].retry_options is None


def test_모델_키가_없으면_503(overrides: dict[Any, Any], monkeypatch: pytest.MonkeyPatch) -> None:
    """GEMINI_API_KEY가 없으면 get_llm_client가 503 DEPENDENCY_UNAVAILABLE을 낸다.

    LLM만 실제 deps를 쓰고 나머지는 가짜로 바꿔, 서버는 뜨고 이 요청만 503이며 Spring은
    불리지 않음을 확인한다.
    """
    from app.deps import get_llm_client

    client, _, tool = _client(overrides)
    del overrides[get_llm_client]
    monkeypatch.delenv("GOOGLE_API_KEY", raising=False)

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    _assert_error(response, 503, "DEPENDENCY_UNAVAILABLE")
    assert tool.calls == []


# ── 체크포인터(DB) 불가 ──


def test_체크포인터를_못_열면_503이고_LLM과_Spring을_부르지_않는다(
    overrides: dict[Any, Any],
) -> None:
    """get_checkpointer가 실패하면(DB 불가) 503 DEPENDENCY_UNAVAILABLE이고 모델과 Spring은
    호출되지 않는다.

    막는 사고: 상태를 저장하지 못하는데 실행이 진행돼 중복 호출과 step 충돌이 생기는 것.
    """
    from app.deps import get_checkpointer
    from app.errors import ApiError

    client, llm, tool = _client(overrides)

    def _db_down() -> None:
        raise ApiError(503, "DEPENDENCY_UNAVAILABLE", "데이터베이스를 사용할 수 없습니다.")

    overrides[get_checkpointer] = _db_down

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    _assert_error(response, 503, "DEPENDENCY_UNAVAILABLE")
    _assert_nothing_called(llm, tool)


def test_앱_시작_때_연_체크포인터가_없으면_503이다(overrides: dict[Any, Any]) -> None:
    """실제 get_checkpointer는 앱이 시작 때 열어 둔 체크포인터가 없으면(DATABASE_URL 없음 등)
    503 DEPENDENCY_UNAVAILABLE을 낸다. 서버는 DB 없이도 뜨고 이 요청만 실패한다.

    TestClient를 with 없이 써서 lifespan이 실행되지 않으므로 app.state에 체크포인터가 없다.

    막는 사고: 체크포인터가 None인 채 그래프가 만들어져 상태가 저장되지 않거나 500이 나는 것.
    """
    from app.deps import get_checkpointer
    from app.main import app

    client, llm, tool = _client(overrides)
    del overrides[get_checkpointer]
    assert not hasattr(app.state, "checkpointer")

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    _assert_error(response, 503, "DEPENDENCY_UNAVAILABLE")
    _assert_nothing_called(llm, tool)


# ── 로그와 응답의 프라이버시 ──


def test_정상_실행_로그에는_runId_stopReason_버전만_있고_context_값은_없다(
    overrides: dict[Any, Any], caplog: pytest.LogCaptureFixture
) -> None:
    """정상 실행 로그에는 runId, stopReason, 프롬프트 버전이 남고 replyText는 남지 않는다.

    막는 사고: 실행 기록이 없어 판단을 추적하지 못하거나, 팀원 답장 글·프롬프트 전문이
    로그에 남는 것 (ai.md 6, 7절).
    """
    caplog.set_level(logging.DEBUG)
    client, _, _ = _client(overrides)

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    assert response.status_code == 200
    for expected in ("987654", "COMPLETED", "team_manager.v5"):
        assert expected in caplog.text
    assert _SECRET_REPLY not in caplog.text


def test_응답에_context_값이_없다(overrides: dict[Any, Any]) -> None:
    """응답 본문 어디에도 요청의 context 값(replyText)이 없다.

    막는 사고: 요청 본문이나 모델 입력이 응답으로 되돌아가는 것.
    """
    client, _, _ = _client(overrides)

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    assert response.status_code == 200
    assert _SECRET_REPLY not in response.text


# ── thread 잠금은 프로세스 공용 ──


async def test_요청마다_새_잠금을_만들지_않고_공용_잠금을_쓴다(overrides: dict[Any, Any]) -> None:
    """같은 threadId의 두 요청이 동시에 와도 모델 판단이 겹치지 않는다.

    thread 직렬화 자체는 test_team_manager_node.py가 확인했다. 여기서는 API가 요청마다
    새 ThreadLocks를 만들지 않고 프로세스 공용 인스턴스(get_thread_locks)를 쓰는지 본다.
    요청마다 새로 만들면 잠금이 서로 달라 두 판단이 겹친다(max_running == 2).
    httpx.AsyncClient + ASGITransport로 한 이벤트 루프에서 두 요청을 동시에 보낸다.

    막는 사고: 같은 방의 두 실행이 동시에 체크포인트와 step을 써서 멱등키가 겹치는 것.
    """
    import httpx

    from app.main import app

    llm = FakeLLM(delay=0.05)
    _wire(overrides, llm, FakeToolClient())

    async with httpx.AsyncClient(
        transport=httpx.ASGITransport(app=app), base_url="http://test"
    ) as client:
        first, second = await asyncio.gather(
            client.post(_PATH, json=_payload(runId="201"), headers=_AUTH),
            client.post(_PATH, json=_payload(runId="202"), headers=_AUTH),
        )

    assert first.status_code == 200
    assert second.status_code == 200
    assert len(llm.calls) == 2
    assert llm.max_running == 1


def test_실행은_주입된_get_thread_locks의_잠금으로_threadId를_보호한다(
    overrides: dict[Any, Any],
) -> None:
    """엔드포인트는 get_thread_locks가 주는 인스턴스로 thread를 잠근다.

    get_thread_locks를 기록용 ThreadLocks로 바꿔 끼우고, 요청의 threadId로 guard가
    불리는지 확인한다.

    막는 사고: 잠금 주입을 건너뛰고 모듈 기본값에 기대어 서버 한 곳에서만 우연히 동작하는 것.
    """
    from app.deps import get_thread_locks
    from app.graphs.locks import ThreadLocks

    guarded: list[str] = []

    class SpyLocks(ThreadLocks):
        def guard(self, thread_id: str) -> Any:
            guarded.append(thread_id)
            return super().guard(thread_id)

    spy = SpyLocks()
    client, _, _ = _client(overrides)
    overrides[get_thread_locks] = lambda: spy

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    assert response.status_code == 200
    assert guarded == ["room:7"]


# ── 예외 → 상태 코드 매핑 (409 / 503 / 500) ──


def test_이미_쓴_run_id는_409이고_context_값이_남지_않는다(
    overrides: dict[Any, Any], caplog: pytest.LogCaptureFixture
) -> None:
    """같은 thread에서 같은 runId를 다시 보내면 409 INVALID_STATE다(재시도해도 같은 결과).

    막는 사고: 중복 요청이 503으로 알려져 Spring이 끝없이 재시도하는 것.
    """
    caplog.set_level(logging.DEBUG)
    client, llm, tool = _client(overrides)
    assert client.post(_PATH, json=_payload(), headers=_AUTH).status_code == 200
    first_calls = len(tool.calls)

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    _assert_error(response, 409, "INVALID_STATE")
    assert len(tool.calls) == first_calls
    assert _SECRET_REPLY not in response.text
    assert _SECRET_REPLY not in caplog.text


def test_Spring_호출_실패는_503이다(
    overrides: dict[Any, Any], caplog: pytest.LogCaptureFixture
) -> None:
    """도구 호출 중 httpx 오류가 새어 나오면 503 DEPENDENCY_UNAVAILABLE이다."""
    import httpx

    caplog.set_level(logging.DEBUG)

    class DownTool(FakeToolClient):
        async def call_tool(self, *args: Any, **kwargs: Any) -> Any:
            raise httpx.ConnectError(_SECRET_REPLY)

    client, _, _ = _client(overrides, tool=DownTool())

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    _assert_error(response, 503, "DEPENDENCY_UNAVAILABLE")
    assert _SECRET_REPLY not in response.text
    assert _SECRET_REPLY not in caplog.text
    assert "ConnectError" in caplog.text


def test_예상_못_한_예외는_500이고_메시지가_남지_않는다(
    overrides: dict[Any, Any], caplog: pytest.LogCaptureFixture
) -> None:
    """모델 호출 중 임의의 RuntimeError는 500 INTERNAL_ERROR다. 응답과 로그에는 클래스 이름만."""
    caplog.set_level(logging.DEBUG)

    class Boom(FakeLLM):
        async def choose_tool(self, **kwargs: Any) -> Any:
            raise RuntimeError(_SECRET_REPLY)

    client, _, _ = _client(overrides, llm=Boom())

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    _assert_error(response, 500, "INTERNAL_ERROR")
    assert _SECRET_REPLY not in response.text
    assert _SECRET_REPLY not in caplog.text
    assert "RuntimeError" in caplog.text


def test_그래프_안에서_난_ValueError는_500이고_409가_아니다(overrides: dict[Any, Any]) -> None:
    """모델 판단 중 난 ValueError는 사전검사 충돌(409)이 아니라 예상 못 한 오류(500)다.

    막는 사고: 버그가 "이미 시작한 run_id" 409로 위장되어 Spring이 재시도 불가로 보는 것.
    """

    class Bad(FakeLLM):
        async def choose_tool(self, **kwargs: Any) -> Any:
            raise ValueError(_SECRET_REPLY)

    client, _, _ = _client(overrides, llm=Bad())

    response = client.post(_PATH, json=_payload(), headers=_AUTH)

    _assert_error(response, 500, "INTERNAL_ERROR")
    assert _SECRET_REPLY not in response.text


# ───────────────────────── 고충 처리 실행과 재개 API (#51 Task 4) ─────────────────────────
#
# POST /internal/v1/runs         COMPLAINT_BATCH(PRIVATE) → 검토를 통과하면 200 INTERRUPTED
# POST /internal/v1/runs/{id}/resume   승인 뒤 같은 본문(RunRequest)으로 재개 → 200 COMPLETED

_COMPLAINT_THREAD = "room:7:private:3:complaint:5"
_HASH = "a" * 64
_REVIEW_PICK = ("review_proposal", {"text": "마감 이틀 전에 진행 상황을 공유한다", "options": ["찬성", "반대"]})
_VOTE_PICK = ("create_rule_vote", {})


def _complaint_payload(**overrides: Any) -> dict[str, Any]:
    """Spring이 보내는 고충 처리 실행 요청(7번 방, 제보자 3, 고충 5). 내용은 가짜다."""
    base = _payload(
        runId="55", trigger="COMPLAINT_BATCH", triggerKey="complaint:5", visibility="PRIVATE",
        privateMemberId="3", threadId=_COMPLAINT_THREAD,
        context={"complaintId": "5", "category": "DELAY", "summary": "작업이 늦어집니다"},
    )
    return {**base, **overrides}


def _resume_payload(**overrides: Any) -> dict[str, Any]:
    """재개 요청: 시작 요청과 같은 본문에 승인된 제안(proposalId 등)이 context에 더해진다."""
    payload = _complaint_payload()
    payload["context"] = {
        **payload["context"], "proposalId": "41", "proposalVersion": "2", "contentHash": _HASH,
    }
    return {**payload, **overrides}


class FakeComplaintToolClient(FakeToolClient):
    """call_tool에 더해 post()(A106·A107·A108)도 답하는 Spring 대역."""

    def __init__(self) -> None:
        super().__init__()
        self.posts: list[str] = []

    async def post(self, path: str, payload: dict[str, Any], *, run_id: str, room_id: str,
                   key: str, is_write: bool, timeout: Any = None) -> Any:
        self.posts.append(path)
        if path.endswith("/approval-requests"):
            return {"id": "9", "proposalVersion": 2, "status": "PENDING"}
        if path.endswith("/reviews"):
            return {"passed": True, "failureReasons": []}
        return {"id": "41", "version": 2, "contentHash": _HASH}


def _resume_path(run_id: str = "55") -> str:
    return f"{_PATH}/{run_id}/resume"


def test_고충_PRIVATE_실행은_검토를_통과하면_200_INTERRUPTED(overrides: dict[Any, Any]) -> None:
    client, llm, tool = _client(
        overrides, FakeLLM(_REVIEW_PICK, _VOTE_PICK), FakeComplaintToolClient()
    )

    response = client.post(_PATH, json=_complaint_payload(), headers=_AUTH)

    assert response.status_code == 200
    body = response.json()
    assert body["stopReason"] == "INTERRUPTED"
    assert body["promptVersion"] == "team_manager.v5"
    assert set(body) == {"stopReason", "modelId", "promptVersion"}
    assert len(llm.calls) == 1  # 멈춘 뒤 모델 호출 없음
    assert sum(path.endswith("/approval-requests") for path in tool.posts) == 1
    assert "작업이 늦어집니다" not in response.text  # 응답에 context 값이 없다


def test_재개_요청은_200_COMPLETED이고_A108은_다시_불리지_않는다(overrides: dict[Any, Any]) -> None:
    client, llm, tool = _client(
        overrides, FakeLLM(_REVIEW_PICK, _VOTE_PICK, None), FakeComplaintToolClient()
    )
    assert client.post(_PATH, json=_complaint_payload(), headers=_AUTH).json()["stopReason"] == "INTERRUPTED"

    response = client.post(_resume_path(), json=_resume_payload(), headers=_AUTH)

    assert response.status_code == 200
    assert response.json()["stopReason"] == "COMPLETED"
    assert response.json()["promptVersion"] == "team_manager.v5"
    assert [c["name"] for c in tool.calls] == ["create_rule_vote"]
    assert sum(path.endswith("/approval-requests") for path in tool.posts) == 1


def test_재개_요청도_토큰이_없거나_틀리면_401이고_아무것도_부르지_않는다(
    overrides: dict[Any, Any],
) -> None:
    client, llm, tool = _client(overrides, FakeLLM(_VOTE_PICK), FakeComplaintToolClient())

    for headers in ({}, {"Authorization": "Bearer wrong"}):
        response = client.post(_resume_path(), json=_resume_payload(), headers=headers)
        _assert_error(response, 401, "UNAUTHENTICATED")

    _assert_nothing_called(llm, tool)


def test_재개_경로와_본문의_runId가_다르면_409이고_아무것도_부르지_않는다(
    overrides: dict[Any, Any],
) -> None:
    client, llm, tool = _client(overrides, FakeLLM(_VOTE_PICK), FakeComplaintToolClient())

    response = client.post(_resume_path("56"), json=_resume_payload(), headers=_AUTH)

    _assert_error(response, 409, "INVALID_STATE")
    _assert_nothing_called(llm, tool)


def test_대기_중이_아닌_실행의_재개는_409이고_context_값이_남지_않는다(
    overrides: dict[Any, Any],
) -> None:
    """시작한 적 없는 실행을 재개하면 409다. 오류 응답에 요약 같은 context 값이 없다."""
    client, llm, tool = _client(overrides, FakeLLM(_VOTE_PICK), FakeComplaintToolClient())

    response = client.post(_resume_path(), json=_resume_payload(), headers=_AUTH)

    _assert_error(response, 409, "INVALID_STATE")
    assert "작업이 늦어집니다" not in response.text
    _assert_nothing_called(llm, tool)


@pytest.mark.parametrize("trigger", ["HOURLY", "REPLY", "ASSIGNMENT_REJECTED"])
def test_고충이_아닌_PRIVATE_트리거는_422_UNSUPPORTED_TRIGGER(
    overrides: dict[Any, Any], trigger: str
) -> None:
    """PRIVATE은 COMPLAINT_BATCH만 허용한다. 다른 트리거가 1:1 thread로 흘러 들어가는 것을 막는다."""
    client, llm, tool = _client(overrides, None, FakeComplaintToolClient())

    response = client.post(
        _PATH,
        json=_payload(trigger=trigger, visibility="PRIVATE", privateMemberId="3",
                      threadId="room:7:private:3"),
        headers=_AUTH,
    )

    _assert_error(response, 422, "UNSUPPORTED_TRIGGER")
    _assert_nothing_called(llm, tool)
