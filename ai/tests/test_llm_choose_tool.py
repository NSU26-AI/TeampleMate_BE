"""도구 선택(LLMClient.choose_tool) 테스트. 대상 모듈은 app.llm.client와 app.tools.spec이다.

choose_tool은 모델에게 도구 목록(ToolSpec)을 보여 주고 "어떤 도구를 어떤 인자로 부를지"를
받는 메서드다. 도구를 실행하지는 않는다(실행과 한도 관리는 app.graphs.team_manager).
OpenAI는 tests/fakes.py의 FakeOpenAI로 대신하고, 응답 항목은 SDK의 실제 타입으로 만들어
진짜 응답과 같은 모양을 유지한다.

응답의 output 항목 종류: reasoning(모델의 추론), function_call(도구 호출), message(문장).
"""

import json
import traceback
from typing import Any

import httpx
import openai
import pytest
from openai.types.responses import (
    ResponseFunctionToolCall,
    ResponseOutputMessage,
    ResponseReasoningItem,
)
from pydantic import BaseModel

from tests.fakes import FakeOpenAI, FakeResponse

_MODEL = "test-model"
_INSTRUCTIONS = "다음에 할 일을 고른다"
_SENTINEL = "SENTINEL-입력-원문"
_INPUT_ITEMS = [{"role": "user", "content": _SENTINEL}]


# 아래 Target·SendArgs·RiskArgs는 도구 인자 모델(args_model)이라 strict 스키마에 실려
# 모델에게 전송된다. 그래서 설명은 docstring을 손대지 않고 # 주석으로 둔다.
# Target은 중첩 객체의 strict 처리를 확인하려고 둔다.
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

# 서버가 주는 원본 모양. 값이 없는 선택 필드는 키 자체가 없다
_REASONING = {
    "type": "reasoning",
    "id": "rs_1",
    "summary": [],
    "encrypted_content": "암호화된-추론",
}
_MESSAGE = {
    "type": "message",
    "id": "msg_1",
    "role": "assistant",
    "status": "completed",
    "content": [{"type": "output_text", "text": "할 일이 없습니다", "annotations": []}],
}


def _raw_call(name: str = "send_message", arguments: str | None = None) -> dict[str, Any]:
    """서버 JSON 모양의 function_call 항목을 만든다. arguments를 주면 깨진 인자를 재현할 수 있다."""
    return {
        "type": "function_call",
        "id": "fc_1",
        "call_id": "call_1",
        "name": name,
        "arguments": json.dumps(_ARGS) if arguments is None else arguments,
        "status": "completed",
    }


def _call_response(*, status: str = "completed", **call: Any) -> FakeResponse:
    """추론 항목 뒤에 function_call이 오는 응답."""
    return FakeResponse(
        status=status,
        output=[
            ResponseReasoningItem.model_validate(_REASONING),
            ResponseFunctionToolCall.model_validate(_raw_call(**call)),
        ],
    )


def _message_response(*, status: str = "completed") -> FakeResponse:
    """도구를 고르지 않고 문장만 답한 응답."""
    return FakeResponse(
        output_text="할 일이 없습니다",
        status=status,
        output=[ResponseOutputMessage.model_validate(_MESSAGE)],
    )


async def _choose(fake: FakeOpenAI) -> Any:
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
    assert call["instructions"] == _INSTRUCTIONS
    assert call["input"] == _INPUT_ITEMS
    assert call["temperature"] == 0
    assert call["store"] is False
    assert call["parallel_tool_calls"] is False


async def test_호출_인자가_재현성과_비저장_규칙을_지킨다() -> None:
    """설정한 모델, temperature 0, store=False, parallel_tool_calls=False, input_items로 호출한다.

    parallel_tool_calls=False는 한 번에 도구를 1개만 고르게 한다.
    막는 사고: 도구 한도 계산이 어긋나거나, 같은 입력에 다른 행동이 나오거나, 응답이 OpenAI에 대화 기록으로 저장되는 것.
    """
    fake = FakeOpenAI(_call_response())

    await _choose(fake)

    assert len(fake.calls) == 1
    _assert_common_args(fake.calls[0])


async def test_넘긴_도구만_strict_function으로_노출한다() -> None:
    """tools에는 넘긴 도구만 있고, 각 항목은 strict function이며 중첩 객체까지 strict 조건을 만족한다.

    막는 사고: 이번 트리거에 허용하지 않은 도구나 내부 정보가 모델에게 보이는 것,
    strict 조건 위반으로 API가 요청을 거절하는 것.
    """
    fake = FakeOpenAI(_call_response())

    await _choose(fake)

    tools = fake.calls[0]["tools"]
    assert [tool["name"] for tool in tools] == ["send_message", "get_risk"]
    for tool in tools:
        # is_write 같은 내부 정보는 모델에 보내지 않는다
        assert set(tool) == {"type", "name", "description", "parameters", "strict"}
        assert tool["type"] == "function"
        assert tool["strict"] is True
    assert tools[0]["description"] == "팀원에게 메시지를 보낸다"
    assert tools[1]["description"] == "위험도를 조회한다"
    assert set(tools[1]["parameters"]["properties"]) == {"task_id"}

    parameters = tools[0]["parameters"]
    assert set(parameters["properties"]) == {"targets", "note"}
    nested = parameters["$defs"]["Target"]
    for node in (parameters, nested, tools[1]["parameters"]):
        assert node["additionalProperties"] is False
        assert set(node["required"]) == set(node["properties"])


async def test_function_call_응답은_ToolCall이_된다() -> None:
    """function_call의 이름, 파싱한 인자, call_id를 ToolCall로 돌려준다.

    call_id는 도구 호출과 그 실행 결과를 짝짓는 값이다.
    막는 사고: 이름·인자·call_id를 잘못 옮겨 다른 호출이 실행되거나 결과를 연결하지 못하는 것.
    """
    fake = FakeOpenAI(_call_response())

    choice = await _choose(fake)

    assert choice.call is not None
    assert choice.call.name == "send_message"
    assert choice.call.args == _ARGS
    assert choice.call.call_id == "call_1"


async def test_output_items는_다음_input에_이어_붙일_수_있다() -> None:
    """output_items는 받은 항목(추론 포함)을 순서대로 담은 dict이고, 서버가 주지 않은 키를 더하지 않는다.

    store=False라 서버가 대화를 기억하지 않으므로 받은 항목을 다음 요청에 그대로 다시 보내야 한다.
    막는 사고: 추론 항목이 빠지거나 None 필드가 더해져 다음 요청이 거절되는 것.
    """
    fake = FakeOpenAI(_call_response())

    choice = await _choose(fake)

    assert choice.output_items == [_REASONING, _raw_call()]
    # 체크포인트와 다음 요청에 실을 수 있게 JSON으로 직렬화된다
    json.dumps(choice.output_items)


async def test_도구_호출이_없으면_call은_None() -> None:
    """function_call이 없는 응답은 재시도 없이 call=None이고 메시지 항목은 남긴다.

    막는 사고: "할 일 없음"을 실패로 보고 재시도해 억지로 도구를 고르게 하는 것.
    """
    fake = FakeOpenAI(_message_response())

    choice = await _choose(fake)

    assert choice.call is None
    assert choice.output_items == [_MESSAGE]
    assert len(fake.calls) == 1


async def test_넘기지_않은_도구_이름도_그대로_돌려준다() -> None:
    """허용하지 않은 도구의 거절은 그래프 몫이라 클라이언트는 고른 이름을 그대로 돌려준다.

    막는 사고: 클라이언트가 조용히 버려서 그래프의 거절 기록과 한도 계산에서 빠지는 것.
    """
    fake = FakeOpenAI(_call_response(name="create_rule_vote"))

    choice = await _choose(fake)

    assert choice.call is not None
    assert choice.call.name == "create_rule_vote"
    assert len(fake.calls) == 1


# 재시도 대상이 되는 응답 모음. 아래 두 테스트가 같은 목록을 쓰며 dict의 키가 테스트 ID가 된다
_FAILURES = {
    "인자_JSON_깨짐": _call_response(arguments='{"targets": ['),
    "인자_빈_문자열": _call_response(arguments=""),
    "인자_객체_아님": _call_response(arguments='["7"]'),
    "incomplete": _call_response(status="incomplete"),
    "failed": _call_response(status="failed"),
    "도구_없는_incomplete": _message_response(status="incomplete"),
    # parallel_tool_calls=False를 어긴 응답. 하나만 고르면 나머지 호출은 짝 없이 남는다
    "function_call_2개": FakeResponse(
        output=[
            ResponseFunctionToolCall.model_validate(_raw_call()),
            ResponseFunctionToolCall.model_validate(
                {**_raw_call(), "id": "fc_2", "call_id": "call_2"}
            ),
        ]
    ),
}


@pytest.mark.parametrize("first", _FAILURES.values(), ids=_FAILURES.keys())
async def test_한_번_실패하면_한_번_재시도해_성공한다(first: FakeResponse) -> None:
    """깨진 인자나 completed가 아닌 status는 1회 재시도하고, 실패한 응답의 항목은 결과에 섞지 않는다.

    막는 사고: 일시적인 오류로 실행이 끝나거나, 실패한 응답의 항목이 이력에 섞여 짝 없는
    function_call이 남는 것.
    """
    fake = FakeOpenAI(first, _call_response())

    choice = await _choose(fake)

    assert choice.call is not None
    assert choice.call.args == _ARGS
    assert choice.output_items == [_REASONING, _raw_call()]
    assert len(fake.calls) == 2
    _assert_common_args(fake.calls[1])
    assert fake.calls[1]["tools"] == fake.calls[0]["tools"]


@pytest.mark.parametrize("failure", _FAILURES.values(), ids=_FAILURES.keys())
async def test_두_번_실패하면_EXTRACTION_FAILED(failure: FakeResponse) -> None:
    """두 번 모두 실패하면 세 번째 호출 없이 ExtractionFailedError를 낸다.

    막는 사고: 무한 재시도, 또는 깨진 인자로 도구를 실행하는 것.
    """
    from app.llm.client import ExtractionFailedError

    fake = FakeOpenAI(failure, failure)

    with pytest.raises(ExtractionFailedError) as error:
        await _choose(fake)

    assert error.value.code == "EXTRACTION_FAILED"
    assert len(fake.calls) == 2


async def test_예외에_입력과_출력_원문이_없다() -> None:
    """예외 문자열, traceback, 예외 연쇄에 입력 원문(모델이 인자에 되풀이한 것 포함)이 없다.

    막는 사고: 고충 같은 민감한 내용이 모델 인자를 거쳐 오류 로그에 남는 것.
    """
    from app.llm.client import ExtractionFailedError

    echoed = _call_response(arguments=f'{{"note": "{_SENTINEL}"')
    fake = FakeOpenAI(echoed, echoed)

    with pytest.raises(ExtractionFailedError) as error:
        await _choose(fake)

    logged = "".join(traceback.format_exception(error.value))
    for text in (str(error.value), repr(error.value), logged):
        assert _SENTINEL not in text
        assert _INSTRUCTIONS not in text
    assert error.value.__cause__ is None
    assert error.value.__context__ is None


async def test_통신_오류는_재시도하지_않고_그대로_올린다() -> None:
    """통신 오류는 EXTRACTION_FAILED로 바꾸지 않고 이 계층에서는 다시 부르지 않고 그대로 올린다.

    막는 사고: 네트워크 장애를 추출 실패로 바꿔 원인을 숨기는 것.
    """
    request = httpx.Request("POST", "https://example.invalid/v1/responses")
    failure = openai.APIConnectionError(request=request)
    fake = FakeOpenAI(failure)

    with pytest.raises(openai.APIConnectionError) as error:
        await _choose(fake)

    assert error.value is failure
    assert len(fake.calls) == 1
