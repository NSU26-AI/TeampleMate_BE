"""도구 선택(LLMClient.choose_tool)과 도구 결과 항목(tool_result_item) 테스트.

대상 모듈은 app.llm.client와 app.tools.spec이다.

choose_tool은 모델에게 도구 목록(ToolSpec)을 보여 주고 "어떤 도구를 어떤 인자로 부를지"를
받는 메서드다. 도구를 실행하지는 않는다(실행과 한도 관리는 app.graphs.team_manager).
Gemini는 tests/fakes.py의 FakeGemini로 대신하고, 응답은 SDK의 실제 타입으로 만들어
진짜 응답과 같은 모양을 유지한다.

Gemini는 대화를 서버에 두지 않는다. 다음 요청의 contents에 지난 모델 응답(content)과 도구
결과(function_response)를 우리가 다시 실어 보내야 한다. thought_signature는 추론 상태를 담은
바이트라서, 빠뜨리거나 망가뜨리면 다음 요청이 거절된다.
"""

import base64
import json
import logging
import traceback
from typing import Any

import httpx2
import pytest
from google.genai import errors, types
from pydantic import BaseModel

from tests.fakes import FakeGemini, gemini_response

_MODEL = "test-model"
_INSTRUCTIONS = "다음에 할 일을 고른다"
_SENTINEL = "SENTINEL-입력-원문"
_INPUT_ITEMS = [{"role": "user", "parts": [{"text": _SENTINEL}]}]


# 아래 Target·SendArgs·RiskArgs는 도구 인자 모델(args_model)이라 스키마에 실려
# 모델에게 전송된다. 그래서 설명은 docstring을 손대지 않고 # 주석으로 둔다.
# Target은 중첩 객체의 정의가 함께 실리는지 확인하려고 둔다.
class Target(BaseModel):
    member_id: str


class SendArgs(BaseModel):
    # 추가 필드 금지나 필수 지정을 따로 하지 않은 평범한 모델

    targets: list[Target]
    note: str | None = None


class RiskArgs(BaseModel):
    task_id: str


# 모델이 정상으로 낸 인자
_ARGS = {"targets": [{"member_id": "7"}], "note": None}

# thought_signature의 원래 바이트와, JSON으로 직렬화했을 때의 글자(URL-safe base64).
# 일반 base64와 글자가 달라지는 바이트를 골랐다
_SIGNATURE_BYTES = b"\xfb\xff\x00sig"
_SIGNATURE = base64.urlsafe_b64encode(_SIGNATURE_BYTES).decode()

# 서버가 주는 원본 모양. 값이 없는 선택 필드는 키 자체가 없다
_THOUGHT_PART = {"text": "업무량부터 본다", "thought": True}
_MESSAGE_PART = {"text": "할 일이 없습니다"}


def _call_part(
    name: str = "send_message",
    *,
    args: dict[str, Any] | None = _ARGS,
    call_id: str | None = "call_1",
) -> dict[str, Any]:
    """서버 JSON 모양의 function_call part를 만든다. args·call_id에 None을 주면 키를 뺀다."""
    call: dict[str, Any] = {"name": name}
    if args is not None:
        call["args"] = args
    if call_id is not None:
        call["id"] = call_id
    return {"function_call": call, "thought_signature": _SIGNATURE}


def _call_response(
    *, finish_reason: str | None = "STOP", **call: Any
) -> types.GenerateContentResponse:
    """추론 part 뒤에 function_call part가 오는 응답."""
    return gemini_response(
        _THOUGHT_PART, _call_part(**call), finish_reason=finish_reason
    )


def _message_response(
    *, finish_reason: str | None = "STOP"
) -> types.GenerateContentResponse:
    """도구를 고르지 않고 문장만 답한 응답."""
    return gemini_response(_MESSAGE_PART, finish_reason=finish_reason)


async def _choose(fake: FakeGemini) -> Any:
    """쓰기 도구 1개와 조회 도구 1개를 넘겨 choose_tool을 한 번 부른다."""
    from app.llm.client import LLMClient
    from app.tools.spec import ToolSpec

    client = LLMClient(client=fake, model=_MODEL)
    return await client.choose_tool(
        instructions=_INSTRUCTIONS,
        input_items=_INPUT_ITEMS,
        tools=[
            ToolSpec(
                name="send_message",
                description="팀원에게 메시지를 보낸다",
                args_model=SendArgs,
                is_write=True,
            ),
            ToolSpec(
                name="get_risk",
                description="위험도를 조회한다",
                args_model=RiskArgs,
                is_write=False,
            ),
        ],
    )


def _assert_common_args(call: dict[str, Any]) -> None:
    """첫 호출과 재시도가 똑같이 지켜야 하는 호출 인자를 확인한다."""
    assert call["model"] == _MODEL
    assert call["contents"] == _INPUT_ITEMS
    config = call["config"]
    assert isinstance(config, types.GenerateContentConfig)
    assert config.temperature == 0
    assert config.system_instruction == _INSTRUCTIONS
    # SDK가 함수를 스스로 실행하는 기능은 꺼야 한다. 실행과 한도 계산은 그래프의 몫이다
    assert config.automatic_function_calling.disable is True
    # AUTO: 도구를 부를지 문장으로 답할지 모델이 정한다
    assert (
        config.tool_config.function_calling_config.mode
        == types.FunctionCallingConfigMode.AUTO
    )
    assert config.cached_content is None


async def test_호출_인자가_재현성과_실행_통제_규칙을_지킨다() -> None:
    """설정한 모델, temperature 0, system_instruction, input_items, AUTO 모드, 자동 함수 실행 끔으로 호출한다.

    막는 사고: 같은 입력에 다른 행동이 나오거나, SDK가 도구를 스스로 실행해 도구 8회·쓰기 3회
    한도(CLAUDE.md 7절)를 벗어나는 것, "할 일 없음"인데도 도구를 억지로 고르게 하는 것.
    """
    fake = FakeGemini(_call_response())

    await _choose(fake)

    assert len(fake.calls) == 1
    _assert_common_args(fake.calls[0])


async def test_넘긴_도구만_function_declaration으로_노출한다() -> None:
    """tools에는 넘긴 도구만 있고, 각 선언은 이름·설명·인자 JSON Schema만 담는다(중첩 정의 포함).

    막는 사고: 이번 트리거에 허용하지 않은 도구나 is_write 같은 내부 정보가 모델에게 보이는 것,
    중첩 객체의 모양이 빠져 모델이 인자를 잘못 채우는 것.
    """
    fake = FakeGemini(_call_response())

    await _choose(fake)

    tools = fake.calls[0]["config"].tools
    # Tool 1개 안에 함수 선언 목록을 담는다. 검색·코드 실행 같은 내장 도구는 켜지 않는다
    assert len(tools) == 1
    assert isinstance(tools[0], types.Tool)
    assert set(tools[0].model_dump(exclude_none=True)) == {"function_declarations"}

    declarations = tools[0].function_declarations
    assert [item.name for item in declarations] == ["send_message", "get_risk"]
    for item in declarations:
        # is_write 같은 내부 정보는 모델에 보내지 않는다
        assert set(item.model_dump(exclude_none=True)) == {
            "name",
            "description",
            "parameters_json_schema",
        }
    assert declarations[0].description == "팀원에게 메시지를 보낸다"
    assert declarations[1].description == "위험도를 조회한다"

    send, risk = (item.parameters_json_schema for item in declarations)
    assert send == SendArgs.model_json_schema()
    assert risk == RiskArgs.model_json_schema()
    assert set(send["properties"]) == {"targets", "note"}
    assert set(send["$defs"]["Target"]["properties"]) == {"member_id"}
    assert set(risk["properties"]) == {"task_id"}


async def test_function_call_응답은_ToolCall이_된다() -> None:
    """function_call의 이름, 인자, id를 ToolCall의 name, args, call_id로 돌려준다.

    call_id는 도구 호출과 그 실행 결과를 짝짓는 값이다.
    막는 사고: 이름·인자·id를 잘못 옮겨 다른 호출이 실행되거나 결과를 연결하지 못하는 것.
    """
    fake = FakeGemini(_call_response())

    choice = await _choose(fake)

    assert choice.call is not None
    assert choice.call.name == "send_message"
    assert choice.call.args == _ARGS
    assert choice.call.call_id == "call_1"


async def test_args가_없는_function_call은_빈_인자다() -> None:
    """args가 None이면 {}로 돌려준다. 재시도하지 않는다.

    필수 인자가 빠진 것인지는 그래프가 args_model로 검증한다.
    막는 사고: 인자 없는 호출이 None으로 넘어가 그래프가 죽는 것.
    """
    fake = FakeGemini(_call_response(args=None))

    choice = await _choose(fake)

    assert choice.call is not None
    assert choice.call.args == {}
    assert len(fake.calls) == 1


async def test_id가_없는_function_call은_call_id가_빈_문자열이다() -> None:
    """function_call.id가 None이면 call_id는 ""이고, 이력의 content에도 id를 지어 넣지 않는다.

    막는 사고: "None" 같은 가짜 id가 생겨 다음 요청의 호출과 결과가 어긋나는 것.
    """
    fake = FakeGemini(_call_response(call_id=None))

    choice = await _choose(fake)

    assert choice.call is not None
    assert choice.call.call_id == ""
    assert "id" not in choice.output_items[0]["parts"][1]["function_call"]


async def test_output_items는_model_content_1개이고_다음_요청에_실을_수_있다() -> None:
    """output_items는 받은 content(추론 part 포함)를 그대로 담은 dict 1개이고, 서버가 주지 않은 키를 더하지 않는다.

    서버가 대화를 기억하지 않으므로 받은 content를 다음 요청에 그대로 다시 보내야 한다.
    thought_signature는 바이트라서 체크포인트·JSON에 실으려면 base64 문자열이어야 하고,
    다시 types.Content로 읽었을 때 원래 바이트가 되어야 한다.
    막는 사고: 추론 part나 서명이 빠지거나 바뀌어 다음 요청이 거절되는 것.
    """
    fake = FakeGemini(_call_response())

    choice = await _choose(fake)

    assert choice.output_items == [
        {"role": "model", "parts": [_THOUGHT_PART, _call_part()]}
    ]
    # 체크포인트와 다음 요청에 실을 수 있게 JSON으로 직렬화된다
    restored = types.Content.model_validate(
        json.loads(json.dumps(choice.output_items[0]))
    )
    assert restored.parts[1].thought_signature == _SIGNATURE_BYTES
    assert restored.parts[1].function_call.args == _ARGS


async def test_content에_role이_없으면_model로_채운다() -> None:
    """role 없이 온 content는 output_items에 role="model"로 담는다.

    막는 사고: role 없는 항목이 이력에 남아 다음 요청에서 사용자 발화로 읽히거나 거절되는 것.
    """
    fake = FakeGemini(gemini_response(_MESSAGE_PART, role=None))

    choice = await _choose(fake)

    assert choice.output_items == [{"role": "model", "parts": [_MESSAGE_PART]}]


async def test_도구_호출이_없으면_call은_None() -> None:
    """function_call이 없는 응답은 재시도 없이 call=None이고 모델의 content는 남긴다.

    막는 사고: "할 일 없음"을 실패로 보고 재시도해 억지로 도구를 고르게 하는 것.
    """
    fake = FakeGemini(_message_response())

    choice = await _choose(fake)

    assert choice.call is None
    assert choice.output_items == [{"role": "model", "parts": [_MESSAGE_PART]}]
    assert len(fake.calls) == 1


async def test_넘기지_않은_도구_이름도_그대로_돌려준다() -> None:
    """허용하지 않은 도구의 거절은 그래프 몫이라 클라이언트는 고른 이름을 그대로 돌려준다.

    막는 사고: 클라이언트가 조용히 버려서 그래프의 거절 기록과 한도 계산에서 빠지는 것.
    """
    fake = FakeGemini(_call_response(name="create_rule_vote"))

    choice = await _choose(fake)

    assert choice.call is not None
    assert choice.call.name == "create_rule_vote"
    assert len(fake.calls) == 1


# 재시도 대상이 되는 응답 모음. 아래 두 테스트가 같은 목록을 쓰며 dict의 키가 테스트 ID가 된다
_FAILURES = {
    # 모델이 함수 호출 형식을 깨뜨리면 Gemini는 이 finish_reason으로 알린다
    "MALFORMED_FUNCTION_CALL": _call_response(finish_reason="MALFORMED_FUNCTION_CALL"),
    "MAX_TOKENS": _call_response(finish_reason="MAX_TOKENS"),
    "SAFETY": _call_response(finish_reason="SAFETY"),
    "finish_reason_없음": _call_response(finish_reason=None),
    "도구_없는_MAX_TOKENS": _message_response(finish_reason="MAX_TOKENS"),
    # 하나만 고르면 나머지 호출은 결과 없이 남는다. Gemini에는 병렬 호출을 끄는 설정이 없다
    "function_call_2개": gemini_response(
        _call_part(), _call_part(call_id="call_2")
    ),
    "candidates_없음": types.GenerateContentResponse(),
    "candidates_빈_목록": types.GenerateContentResponse(candidates=[]),
    "content_없음": types.GenerateContentResponse(
        candidates=[types.Candidate(finish_reason="STOP")]
    ),
    "parts_없음": types.GenerateContentResponse(
        candidates=[
            types.Candidate(content=types.Content(role="model"), finish_reason="STOP")
        ]
    ),
    "parts_빈_목록": gemini_response(),
}


@pytest.mark.parametrize("first", _FAILURES.values(), ids=_FAILURES.keys())
async def test_한_번_실패하면_한_번_재시도해_성공한다(
    first: types.GenerateContentResponse,
) -> None:
    """읽을 수 없는 응답은 1회 재시도하고, 실패한 응답의 content는 결과에 섞지 않는다.

    막는 사고: 일시적인 오류로 실행이 끝나거나, 실패한 응답의 항목이 이력에 섞여 짝 없는
    function_call이 남는 것.
    """
    fake = FakeGemini(first, _call_response())

    choice = await _choose(fake)

    assert choice.call is not None
    assert choice.call.args == _ARGS
    assert choice.output_items == [
        {"role": "model", "parts": [_THOUGHT_PART, _call_part()]}
    ]
    assert len(fake.calls) == 2
    _assert_common_args(fake.calls[1])
    assert fake.calls[1]["config"].tools == fake.calls[0]["config"].tools


@pytest.mark.parametrize("failure", _FAILURES.values(), ids=_FAILURES.keys())
async def test_두_번_실패하면_EXTRACTION_FAILED(
    failure: types.GenerateContentResponse,
) -> None:
    """두 번 모두 실패하면 세 번째 호출 없이 ExtractionFailedError를 낸다.

    막는 사고: 무한 재시도, 또는 잘못된 응답의 도구를 실행하는 것.
    """
    from app.llm.client import ExtractionFailedError

    fake = FakeGemini(failure, failure)

    with pytest.raises(ExtractionFailedError) as error:
        await _choose(fake)

    assert error.value.code == "EXTRACTION_FAILED"
    assert len(fake.calls) == 2


@pytest.mark.parametrize(
    "echoed",
    [
        _call_response(
            args={"note": _SENTINEL}, finish_reason="MALFORMED_FUNCTION_CALL"
        ),
        gemini_response(
            _call_part(args={"note": _SENTINEL}),
            _call_part(args={"note": _SENTINEL}, call_id="call_2"),
        ),
    ],
    ids=["MALFORMED_FUNCTION_CALL", "function_call_2개"],
)
async def test_예외에_입력과_출력_원문이_없다(
    echoed: types.GenerateContentResponse,
) -> None:
    """예외 문자열, traceback, 예외 연쇄에 입력 원문(모델이 인자에 되풀이한 것 포함)이 없다.

    막는 사고: 고충 같은 민감한 내용이 모델 인자를 거쳐 오류 로그에 남는 것.
    """
    from app.llm.client import ExtractionFailedError

    fake = FakeGemini(echoed, echoed)

    with pytest.raises(ExtractionFailedError) as error:
        await _choose(fake)

    logged = "".join(traceback.format_exception(error.value))
    for text in (str(error.value), repr(error.value), logged):
        assert _SENTINEL not in text
        assert _INSTRUCTIONS not in text
    assert error.value.__cause__ is None
    assert error.value.__context__ is None


@pytest.mark.parametrize(
    "failure",
    [
        errors.ServerError(500, {"error": {"code": 500, "status": "INTERNAL"}}),
        errors.ServerError(502, {"error": {"code": 502, "status": "BAD_GATEWAY"}}),
        errors.ServerError(504, {"error": {"code": 504, "status": "DEADLINE_EXCEEDED"}}),
        errors.ClientError(400, {"error": {"code": 400, "status": "INVALID_ARGUMENT"}}),
        httpx2.ConnectError("연결 실패"),
    ],
    ids=["서버_500", "서버_502", "서버_504", "요청_400", "연결_실패"],
)
async def test_통신_오류는_재시도하지_않고_그대로_올린다(failure: Exception) -> None:
    """통신 오류는 EXTRACTION_FAILED로 바꾸지 않고 이 계층에서는 다시 부르지 않고 그대로 올린다.

    막는 사고: 네트워크 장애나 하루 한도 초과를 추출 실패로 바꿔 원인을 숨기는 것.
    """
    fake = FakeGemini(failure)

    with pytest.raises(type(failure)) as error:
        await _choose(fake)

    assert error.value is failure
    assert len(fake.calls) == 1


# --- 호출 한도(429)·일시 장애(503) 재시도 ---


class FakeSleep:
    """asyncio.sleep 대역. 실제로 기다리지 않고 요청받은 초만 기록한다."""

    def __init__(self) -> None:
        self.waits: list[float] = []

    async def __call__(self, seconds: float) -> None:
        self.waits.append(seconds)


def _rate_limited() -> errors.ClientError:
    """Gemini의 호출 한도 초과 응답. 메시지에 원문이 섞인 상황을 흉내 낸다."""
    return errors.ClientError(
        429, {"error": {"code": 429, "message": _SENTINEL, "status": "RESOURCE_EXHAUSTED"}}
    )


def _unavailable() -> errors.ServerError:
    """Gemini의 일시 장애 응답. SDK는 5xx를 ServerError로 올리고 code에 상태 코드를 담는다."""
    return errors.ServerError(
        503, {"error": {"code": 503, "message": _SENTINEL, "status": "UNAVAILABLE"}}
    )


# 다시 부르는 오류 두 가지. 테스트마다 (예외를 만드는 함수, 상태 코드)로 받는다
_RETRYABLE = pytest.mark.parametrize(
    ("make_error", "code"),
    [(_rate_limited, 429), (_unavailable, 503)],
    ids=["한도_429", "장애_503"],
)


def _rate_client(fake: FakeGemini, sleep: FakeSleep) -> Any:
    from app.llm.client import LLMClient

    return LLMClient(client=fake, model=_MODEL, sleep=sleep)


async def _choose_with(client: Any) -> Any:
    """도구 없이 choose_tool을 부른다. 재시도 동작만 보는 데는 도구 목록이 필요 없다."""
    return await client.choose_tool(
        instructions=_INSTRUCTIONS, input_items=_INPUT_ITEMS, tools=[]
    )


@_RETRYABLE
async def test_429나_503이면_30초_기다렸다가_한_번_더_부른다(
    make_error: Any, code: int, caplog: pytest.LogCaptureFixture
) -> None:
    """같은 모델·입력·설정으로 다시 부르고, 로그에는 상태 코드와 재시도 사실만 남는다.

    막는 사고: 분당 한도나 일시 장애에 한 번 걸려 실행이 FAILED로 끝나는 것.
    """
    caplog.set_level(logging.DEBUG, logger="app.llm.client")
    fake = FakeGemini(make_error(), _message_response())
    sleep = FakeSleep()

    choice = await _choose_with(_rate_client(fake, sleep))

    assert choice.call is None
    assert sleep.waits == [30]
    assert len(fake.calls) == 2
    assert fake.calls[0] == fake.calls[1]
    assert f"code={code}" in caplog.text
    assert _SENTINEL not in caplog.text
    assert _INSTRUCTIONS not in caplog.text


@_RETRYABLE
async def test_두_번째도_실패하면_그_예외를_올린다(make_error: Any, code: int) -> None:
    """더 기다리지 않는다. 첫 번째 예외(메시지에 원문)는 새 예외에 연결하지 않는다."""
    first, second = make_error(), make_error()
    fake = FakeGemini(first, second)
    sleep = FakeSleep()

    with pytest.raises(type(second)) as error:
        await _choose_with(_rate_client(fake, sleep))

    assert error.value is second
    assert error.value.code == code
    assert error.value.__context__ is None
    assert sleep.waits == [30]
    assert len(fake.calls) == 2


@pytest.mark.parametrize(
    ("make_first", "make_later"),
    [
        (_rate_limited, _rate_limited),
        (_unavailable, _unavailable),
        (_rate_limited, _unavailable),
        (_unavailable, _rate_limited),
    ],
    ids=["429_뒤_429", "503_뒤_503", "429_뒤_503", "503_뒤_429"],
)
async def test_재시도는_429와_503을_합쳐_클라이언트_하나에서_최대_한_번이다(
    make_first: Any, make_later: Any
) -> None:
    """LLMClient는 요청(=실행 1번)마다 만들어진다. 다음 도구 선택에서 다시 실패하면 바로 올린다.

    막는 사고: 판단할 때마다 30초씩 쌓여 Spring의 읽기 제한 90초를 넘기는 것.
    """
    later = make_later()
    fake = FakeGemini(make_first(), _message_response(), later)
    sleep = FakeSleep()
    client = _rate_client(fake, sleep)
    await _choose_with(client)

    with pytest.raises(type(later)) as error:
        await _choose_with(client)

    assert error.value is later
    assert sleep.waits == [30]
    assert len(fake.calls) == 3


async def test_429_재시도는_형식_오류_재시도_횟수를_쓰지_않는다() -> None:
    """429 뒤에 끊긴 답이 와도 형식 오류의 1회 재시도는 그대로 남아 있다."""
    fake = FakeGemini(
        _rate_limited(), _message_response(finish_reason="MAX_TOKENS"), _message_response()
    )

    choice = await _choose_with(_rate_client(fake, FakeSleep()))

    assert choice.call is None
    assert len(fake.calls) == 3


async def test_429_재시도는_도구를_두_번_실행하지_않는다() -> None:
    """실제 LLMClient를 팀 매니저 그래프에 끼워 확인한다. 다시 하는 것은 모델 호출뿐이다.

    막는 사고: 재시도가 그래프 단계를 다시 돌려 쓰기 도구(메시지 발송 등)가 두 번 나가는 것.
    """
    from langgraph.checkpoint.memory import InMemorySaver

    from tests.test_team_manager_node import FakeToolClient, _request, _run

    fake = FakeGemini(
        _call_response(
            name="save_reply_class",
            args={"replyMessageId": "55", "classification": "DONE"},
        ),
        _rate_limited(),
        _message_response(),
    )
    tool = FakeToolClient()

    stop = await _run(
        _rate_client(fake, FakeSleep()), tool, _request(), checkpointer=InMemorySaver()
    )

    assert stop == "COMPLETED"
    assert [call["name"] for call in tool.calls] == ["save_reply_class"]
    assert fake.calls[1] == fake.calls[2]


# --- 도구 결과 항목 ---


@pytest.mark.parametrize(
    ("call_id", "expected_response"),
    [
        pytest.param(
            "call_1",
            {"name": "get_risk", "id": "call_1", "response": {"output": "결과"}},
            id="id_있음",
        ),
        pytest.param(
            "", {"name": "get_risk", "response": {"output": "결과"}}, id="id_없음"
        ),
    ],
)
def test_도구_결과는_user_role의_function_response다(
    call_id: str, expected_response: dict[str, Any]
) -> None:
    """tool_result_item은 Gemini가 받는 function_response 항목을 만든다. call_id가 ""이면 id 키가 없다.

    막는 사고: 결과의 모양이 틀려 다음 요청이 거절되거나, 빈 id가 실려 호출과 어긋나는 것.
    """
    from app.llm.client import tool_result_item

    item = tool_result_item("get_risk", call_id, "결과")

    assert item == {"role": "user", "parts": [{"function_response": expected_response}]}
    # SDK의 Content로 읽을 수 있어야 contents에 실을 수 있다
    types.Content.model_validate(item)
