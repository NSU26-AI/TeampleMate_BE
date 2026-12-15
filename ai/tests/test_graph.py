"""팀 매니저 그래프 테스트. 모델 판단(decide)과 도구 실행(execute)은 Fake로 대신한다.

대상 모듈은 app.graphs.team_manager다. LLM과 Spring 없이 루프·한도·재개 규칙만 검증한다.

LangGraph 용어
- 그래프: 노드(함수)를 선으로 이은 흐름. 여기서는 decide -> execute -> decide 반복(상태 머신).
- state: 노드가 읽고 갱신하는 값 묶음(TeamManagerState).
- 체크포인터: 노드가 끝날 때마다 state를 저장한다. InMemorySaver는 메모리에 저장하는 테스트용이다.
- thread_id: 저장한 state를 구분하는 키. run_id: 실행 한 번의 ID.
- 재개: 중간에 끊긴 실행을 저장 지점부터 잇는다.
- step: 실행 안의 도구 호출 순번. run_id와 함께 멱등키가 된다.

_READ/_WRITE는 모델이 골랐다고 가정하는 (도구 이름, 인자)다.

input_items의 모양(Gemini의 Content)
- 모델의 응답: {"role": "model", "parts": [..., {"function_call": {id, name, args}}]}
- 도구 결과:   {"role": "user", "parts": [{"function_response": {id, name, response}}]}
"""

import ast
import asyncio
import copy
import inspect
import json
from typing import Any

import httpx
import pytest
from google.genai import types
from langgraph.checkpoint.memory import InMemorySaver
from pydantic import BaseModel, Field

from app.tools.client import ToolError, ToolResultUnknownError
from app.tools.spec import ToolCall, ToolChoice, ToolSpec

_RUN_ID = "101"
_ROOM_ID = "7"
_THREAD_ID = "room:7"
# 그래프가 멈추지 않을 때 재귀 한도(10007)까지 돌지 않게 하는 안전장치
_MAX_DECISIONS = 30


# ReadArgs·SendArgs는 도구 인자 모델이라 docstring이 스키마에 실릴 수 있어 # 주석만 쓴다.
# alias는 openapi 필드명(memberId)이다(Java의 @JsonProperty).
class ReadArgs(BaseModel):
    member_id: str = Field(alias="memberId")


class SendArgs(BaseModel):
    member_id: str = Field(alias="memberId")
    text: str


# 이번 실행에 허용한 도구. 조회 1개(get_workload)와 쓰기 1개(send_message)
_TOOLS = [
    ToolSpec(
        name="get_workload",
        description="업무량을 조회한다",
        args_model=ReadArgs,
        is_write=False,
    ),
    ToolSpec(
        name="send_message",
        description="메시지를 보낸다",
        args_model=SendArgs,
        is_write=True,
    ),
]

_READ = ("get_workload", {"memberId": "3"})
_WRITE = ("send_message", {"memberId": "3", "text": "hello"})

# 모델의 선택 하나. None이면 도구를 고르지 않은 것
Pick = tuple[str, dict[str, Any]] | None


# ToolError와 달리 그래프가 잡지 않으므로 실행이 그 자리에서 중단된다
class Crash(Exception):
    """실행 도중 프로세스가 죽은 상황. 그래프가 처리하는 도구 오류가 아니다."""


class FakeDecide:
    """정한 순서대로 도구를 고른다. 순서가 끝나면 도구를 고르지 않는다.

    `repeat`를 주면 끝없이 같은 선택을 반복한다.

    실제로는 LLMClient.choose_tool이 하는 '무엇을 할지' 판단의 대역이다.
    """

    def __init__(
        self,
        *picks: Pick,
        repeat: Pick = None,
        first_no: int = 1,
        with_id: bool = True,
    ) -> None:
        # with_id=False는 function_call에 id가 없는 응답(call_id="")을 흉내 낸다
        self._with_id = with_id
        self._picks = list(picks)
        self._repeat = repeat
        self._no = first_no
        self.states: list[dict[str, Any]] = []
        self.choices: list[ToolChoice] = []

    async def __call__(self, state: Any) -> ToolChoice:
        """그래프의 decide 노드가 부른다. 받은 state를 복사해 두고 다음 선택을 돌려준다.

        deepcopy로 떠 두어야 그 뒤에 state가 바뀌어도 '판단 시점의 값'을 확인할 수 있다.
        no는 msg_1, call_1처럼 응답마다 다른 ID를 만드는 번호다.
        """
        if len(self.states) >= _MAX_DECISIONS:
            raise AssertionError("그래프가 끝나지 않고 계속 판단합니다")
        self.states.append(copy.deepcopy(dict(state)))

        pick = self._picks.pop(0) if self._picks else self._repeat
        no, self._no = self._no, self._no + 1
        if pick is None:
            choice = ToolChoice(
                call=None,
                output_items=[{"role": "model", "parts": [{"text": f"msg_{no}"}]}],
            )
        else:
            name, args = pick
            call_id = f"call_{no}" if self._with_id else ""
            function_call: dict[str, Any] = {"name": name, "args": copy.deepcopy(args)}
            if call_id:
                function_call["id"] = call_id
            choice = ToolChoice(
                call=ToolCall(name=name, args=copy.deepcopy(args), call_id=call_id),
                # 추론 part와 도구 호출 part가 한 content에 담긴다. 서명은 base64 문자열
                output_items=[
                    {
                        "role": "model",
                        "parts": [
                            {"text": f"rs_{no}", "thought": True},
                            {
                                "function_call": function_call,
                                "thought_signature": "c2ln",
                            },
                        ],
                    }
                ],
            )
        self.choices.append(choice)
        return choice


class FakeExecute:
    """`SpringToolClient.call_tool`과 같은 시그니처로 받은 호출을 기록한다.

    Spring을 부르지 않고, 그래프가 무엇을 몇 번 실행했는지 확인하는 데 쓴다.
    """

    def __init__(self, *results: Any, always: Any = None) -> None:
        self._results = list(results)
        self._always = always
        self.calls: list[dict[str, Any]] = []

    async def __call__(
        self,
        name: str,
        payload: dict[str, Any],
        *,
        run_id: str,
        room_id: str,
        step: int,
        is_write: bool,
    ) -> Any:
        """execute 노드가 부른다. 호출을 기록하고 준비한 결과를 돌려준다.

        결과가 예외 객체면 던진다. None이면 성공 응답({"ok": True})을 돌려준다.
        """
        self.calls.append(
            {
                "name": name,
                "payload": copy.deepcopy(payload),
                "run_id": run_id,
                "room_id": room_id,
                "step": step,
                "is_write": is_write,
            }
        )
        result = self._results.pop(0) if self._results else self._always
        if isinstance(result, Exception):
            raise result
        return {"ok": True} if result is None else result

    @property
    def names(self) -> list[str]:
        """실행한 도구 이름을 순서대로."""
        return [call["name"] for call in self.calls]

    @property
    def steps(self) -> list[int]:
        """실행마다 받은 step 번호를 순서대로."""
        return [call["step"] for call in self.calls]


def _build(decide: Any, execute: Any, checkpointer: Any = None) -> Any:
    """Fake를 꽂은 그래프를 만든다. 체크포인터를 넘기면 여러 그래프가 저장 상태를 공유한다.

    같은 saver로 그래프를 새로 만드는 것은 "프로세스가 다시 뜬 상황"을 흉내 낸다.
    """
    from app.graphs.team_manager import build_team_manager_graph

    return build_team_manager_graph(
        decide=decide,
        tools=_TOOLS,
        execute=execute,
        checkpointer=checkpointer if checkpointer is not None else InMemorySaver(),
    )


async def _start(
    graph: Any,
    *,
    run_id: str = _RUN_ID,
    room_id: str = _ROOM_ID,
    thread_id: str = _THREAD_ID,
) -> Any:
    """start_run(새 실행)을 기본 ID로 부르는 도우미."""
    from app.graphs.team_manager import start_run

    return await start_run(graph, run_id=run_id, room_id=room_id, thread_id=thread_id)


async def _resume(
    graph: Any, *, run_id: str = _RUN_ID, thread_id: str = _THREAD_ID
) -> Any:
    """resume_run(끊긴 실행 잇기)을 기본 ID로 부르는 도우미."""
    from app.graphs.team_manager import resume_run

    return await resume_run(graph, run_id=run_id, thread_id=thread_id)


async def _run(decide: FakeDecide, execute: FakeExecute) -> Any:
    """그래프를 만들어 한 번 끝까지 실행하고 마지막 state를 돌려준다."""
    return await _start(_build(decide, execute))


def _response_of(item: dict[str, Any]) -> dict[str, Any]:
    """도구 결과 항목에서 function_response를 꺼낸다. 모양이 다르면 여기서 실패한다."""
    assert item.get("role") == "user", "도구 결과 항목이 아닙니다"
    (part,) = item["parts"]  # part는 정확히 1개
    assert set(part) == {"function_response"}
    return part["function_response"]


def _outputs(state: Any) -> dict[str, str]:
    """call_id별 도구 결과 문자열. 모든 function_call에 짝이 하나씩 있는지도 확인한다.

    Gemini는 function_call이 담긴 model content 바로 뒤에 같은 id·name의 function_response가
    있어야 다음 요청을 받는다.
    """
    items = state["input_items"]
    outputs: dict[str, str] = {}
    call_count = response_count = 0
    for index, item in enumerate(items):
        parts = item["parts"]
        response_count += sum("function_response" in part for part in parts)
        for part in parts:
            if "function_call" not in part:
                continue
            call_count += 1
            call = part["function_call"]
            assert index + 1 < len(items), "function_call 뒤에 결과가 없습니다"
            response = _response_of(items[index + 1])
            assert response["name"] == call["name"]
            assert response.get("id") == call.get("id")
            assert set(response["response"]) == {"output"}
            assert isinstance(response["response"]["output"], str)
            outputs[call.get("id", "")] = response["response"]["output"]
    # 호출 없는 결과가 끼어 있지 않다
    assert response_count == call_count
    return outputs


# --- 기본 흐름 ---


async def test_도구를_고르지_않으면_COMPLETED() -> None:
    """모델이 도구를 고르지 않으면 실행 없이 끝나고 응답 항목은 이력에 남는다.

    막는 사고: 할 일이 없는데 루프가 계속 돌거나 도구가 실행되는 것.
    """
    decide, execute = FakeDecide(), FakeExecute()

    state = await _run(decide, execute)

    assert state["stop_reason"] == "COMPLETED"
    assert state["tool_call_count"] == 0
    assert state["write_call_count"] == 0
    assert execute.calls == []
    assert len(decide.states) == 1
    assert state["input_items"][-1:] == decide.choices[0].output_items


async def test_허용_도구는_검증한_인자와_실행_정보로_실행한다() -> None:
    """execute에는 도구 이름, openapi 필드명 그대로의 인자, run_id, room_id, is_write를 넘긴다.

    막는 사고: 다른 방·다른 실행으로 요청되거나, 쓰기 여부가 틀려 재시도 규칙이 잘못 적용되는 것.
    """
    decide, execute = FakeDecide(_READ, _WRITE), FakeExecute()

    state = await _run(decide, execute)

    assert [
        (c["name"], c["payload"], c["run_id"], c["room_id"], c["is_write"])
        for c in execute.calls
    ] == [
        ("get_workload", {"memberId": "3"}, _RUN_ID, _ROOM_ID, False),
        ("send_message", {"memberId": "3", "text": "hello"}, _RUN_ID, _ROOM_ID, True),
    ]
    assert state["stop_reason"] == "COMPLETED"
    assert state["tool_call_count"] == 2
    assert state["write_call_count"] == 1


async def test_output_items와_도구_결과를_순서대로_이어_붙인다() -> None:
    """choose_tool의 output_items를 순서 그대로 붙이고 그 뒤에 같은 call_id의 결과를 붙인다.

    슬라이싱(second[:len(first)])으로 앞 이력이 그대로 있고 뒤에만 덧붙었는지 본다.
    막는 사고: 모델이 앞선 도구 결과를 보지 못하거나, 호출과 결과의 순서가 깨져 API가 거절하는 것.
    """
    decide = FakeDecide(_READ, _WRITE)
    execute = FakeExecute({"load": "busy-marker"}, {"messageId": "msg-marker"})

    state = await _run(decide, execute)

    first, second, third = (s["input_items"] for s in decide.states)
    assert second[: len(first)] == first
    assert second[len(first) : -1] == decide.choices[0].output_items
    assert third[: len(second)] == second
    assert third[len(second) : -1] == decide.choices[1].output_items
    assert state["input_items"] == third + decide.choices[2].output_items
    for items, call_id, marker in (
        (second, "call_1", "busy-marker"),
        (third, "call_2", "msg-marker"),
    ):
        response = _response_of(items[-1])
        assert response["id"] == call_id
        assert marker in response["response"]["output"]


async def test_call_id가_없어도_도구_결과를_짝지어_붙인다() -> None:
    """call_id가 ""이면 결과 항목에 id 키 없이 같은 이름으로 붙인다.

    막는 사고: 빈 id가 실려 다음 요청에서 호출과 결과가 어긋나는 것.
    """
    decide = FakeDecide(_READ, with_id=False)

    state = await _run(decide, FakeExecute({"load": "busy-marker"}))

    response = _response_of(decide.states[1]["input_items"][-1])
    assert response["name"] == "get_workload"
    assert "id" not in response
    assert "busy-marker" in response["response"]["output"]
    assert state["stop_reason"] == "COMPLETED"


async def test_input_items는_모두_Gemini_Content로_읽힌다() -> None:
    """성공·거절 결과가 섞인 이력의 모든 항목이 SDK의 Content 검증을 통과한다.

    다음 요청의 contents에 그대로 실리는 값이다(Content는 모르는 키를 거절한다).
    막는 사고: 다른 제공자 모양의 항목이 섞여 다음 LLM 호출이 실패하는 것.
    """
    decide = FakeDecide(_READ, ("create_rule_vote", {"text": "rule"}), _WRITE)

    state = await _run(decide, FakeExecute())

    for item in state["input_items"]:
        types.Content.model_validate(item)
    assert len(_outputs(state)) == 3


def test_그래프는_제공자_SDK를_직접_import하지_않는다() -> None:
    """app.graphs.team_manager는 google·openai 패키지를 직접 import하지 않는다.

    ast는 소스 코드를 문법 트리로 읽는 표준 모듈이다.
    막는 사고: 결과 항목의 모양이 그래프에 흩어져 제공자를 바꿀 때 그래프까지 고쳐야 하는 것.
    """
    import app.graphs.team_manager as module

    imported: list[str] = []
    for node in ast.walk(ast.parse(inspect.getsource(module))):
        if isinstance(node, ast.Import):
            imported += [alias.name for alias in node.names]
        elif isinstance(node, ast.ImportFrom):
            imported.append(node.module or "")

    assert not [n for n in imported if n.split(".")[0] in {"google", "openai"}]


# --- 한도: 도구 8회·쓰기 3회 ---


async def test_도구_8회까지_실행하고_9번째는_실행하지_않는다() -> None:
    """한 번 실행에 도구 8회를 넘으면 execute 없이 루프를 끝낸다.

    한도는 PRD의 '한 번 실행에 도구 8회'다(CLAUDE.md 7절).
    막는 사고: 모델이 같은 도구를 끝없이 부르는 것.
    """
    decide, execute = FakeDecide(repeat=_READ), FakeExecute()

    state = await _run(decide, execute)

    assert len(execute.calls) == 8
    assert state["stop_reason"] == "TOOL_BUDGET_EXCEEDED"
    assert len(decide.states) <= 9
    # 거절한 9번째 호출에도 결과 항목이 있다
    assert len(_outputs(state)) == len(decide.states)


async def test_쓰기_3회까지_실행하고_4번째는_실행하지_않는다() -> None:
    """한 번 실행에 쓰기 3회를 넘으면 execute 없이 루프를 끝낸다.

    한도는 '한 번 실행에 쓰기 3회'다(CLAUDE.md 7절).
    막는 사고: 한 번의 실행이 팀원에게 메시지를 연달아 보내는 것.
    """
    decide, execute = FakeDecide(repeat=_WRITE), FakeExecute()

    state = await _run(decide, execute)

    assert len(execute.calls) == 3
    assert state["stop_reason"] == "TOOL_BUDGET_EXCEEDED"
    assert len(decide.states) == 4
    assert "call_4" in _outputs(state)


async def test_쓰기를_3회_써도_읽기는_계속_실행한다() -> None:
    """쓰기 한도를 다 쓴 것만으로는 끝나지 않고, 남은 도구 한도로 읽을 수 있다.

    막는 사고: 두 한도를 혼동해 쓰기를 다 쓴 순간 조회까지 막는 것.
    """
    decide = FakeDecide(_WRITE, _WRITE, _WRITE, _READ)
    execute = FakeExecute()

    state = await _run(decide, execute)

    assert len(execute.calls) == 4
    assert state["stop_reason"] == "COMPLETED"
    assert state["tool_call_count"] == 4
    assert state["write_call_count"] == 3


async def test_계속_실패하는_도구는_8번_실행하고_끝낸다() -> None:
    """실패한 호출도 한도에 센다.

    막는 사고: 실패를 세지 않아 고장 난 도구를 무한히 다시 부르는 것.
    """
    decide = FakeDecide(repeat=_READ)
    execute = FakeExecute(always=ToolError(404, "NOT_FOUND", "없습니다"))

    state = await _run(decide, execute)

    assert len(execute.calls) == 8
    assert state["stop_reason"] == "TOOL_BUDGET_EXCEEDED"


async def test_실패한_쓰기도_쓰기_한도에_센다() -> None:
    """Spring이 거절한 쓰기 3번 뒤의 4번째 쓰기는 실행하지 않는다.

    막는 사고: 거절된 쓰기를 문구만 바꿔 계속 시도하는 것.
    """
    decide = FakeDecide(repeat=_WRITE)
    execute = FakeExecute(always=ToolError(429, "FOLLOWUP_LIMIT", "하루 1회"))

    state = await _run(decide, execute)

    assert len(execute.calls) == 3
    assert state["stop_reason"] == "TOOL_BUDGET_EXCEEDED"


async def test_도구_거절은_요약해_모델에_돌려주고_계속한다() -> None:
    """하루 1회 팔로업 초과(429 FOLLOWUP_LIMIT)는 종료하지 않고 코드를 모델에게 알린다.

    막는 사고: 거절 한 번에 실행이 죽거나, 모델이 거절 사실을 모른 채 성공했다고 판단하는 것.
    """
    decide = FakeDecide(_WRITE, _READ)
    execute = FakeExecute(ToolError(429, "FOLLOWUP_LIMIT", "하루 1회"))

    state = await _run(decide, execute)

    assert execute.names == ["send_message", "get_workload"]
    assert state["stop_reason"] == "COMPLETED"
    assert "FOLLOWUP_LIMIT" in _outputs(state)["call_1"]
    last = _response_of(decide.states[1]["input_items"][-1])
    assert "FOLLOWUP_LIMIT" in last["response"]["output"]


# --- 실행 전에 거절 ---


async def test_허용_밖_도구는_실행하지_않고_알린다() -> None:
    """트리거에 허용하지 않은 도구는 TOOL_NOT_ALLOWED로 거절하고 도구 한도에 센다.

    트리거마다 쓸 수 있는 도구가 다르다.
    막는 사고: 예를 들어 고충 접수 직후에 규칙 투표 생성이 실행되는 것.
    """
    decide = FakeDecide(("create_rule_vote", {"text": "rule"}))
    execute = FakeExecute()

    state = await _run(decide, execute)

    assert execute.calls == []
    assert state["tool_call_count"] == 1
    assert state["stop_reason"] == "COMPLETED"
    assert "TOOL_NOT_ALLOWED" in _outputs(state)["call_1"]


@pytest.mark.parametrize(
    "pick",
    [
        ("send_message", {"memberId": "3"}),
        ("send_message", {"memberId": "3", "text": ["a"]}),
        ("get_workload", {}),
    ],
    ids=["필드_누락", "타입_오류", "빈_인자"],
)
async def test_인자_검증_실패는_실행하지_않고_알린다(pick: Pick) -> None:
    """인자는 실행 전에 args_model로 검증하고, 실패하면 TOOL_ARGS_INVALID로 거절한다.

    막는 사고: 모델이 만든 불완전한 값이 Spring으로 넘어가는 것.
    """
    decide, execute = FakeDecide(pick), FakeExecute()

    state = await _run(decide, execute)

    assert execute.calls == []
    assert state["tool_call_count"] == 1
    assert state["stop_reason"] == "COMPLETED"
    assert "TOOL_ARGS_INVALID" in _outputs(state)["call_1"]


@pytest.mark.parametrize(
    "pick",
    [("create_rule_vote", {"text": "rule"}), ("get_workload", {})],
    ids=["허용_밖", "인자_오류"],
)
async def test_실행_전에_거절한_호출도_도구_한도에_센다(pick: Pick) -> None:
    """거절 8번 뒤에는 올바른 호출도 실행하지 않는다.

    `[pick] * 8`은 같은 선택 8개짜리 목록이다.
    막는 사고: 거절만 반복되면 한도에 걸리지 않아 루프가 끝나지 않는 것.
    """
    decide = FakeDecide(*[pick] * 8, _READ)
    execute = FakeExecute()

    state = await _run(decide, execute)

    assert execute.calls == []
    assert state["stop_reason"] == "TOOL_BUDGET_EXCEEDED"
    _outputs(state)


async def test_인자가_틀린_쓰기_호출도_쓰기_한도에_센다() -> None:
    """거절한 쓰기 3번 뒤의 올바른 쓰기는 실행하지 않는다.

    막는 사고: 검증 실패를 빼고 세어 쓰기 시도가 3회를 넘는 것.
    """
    bad_write = ("send_message", {"memberId": "3"})
    decide = FakeDecide(bad_write, bad_write, bad_write, _WRITE)
    execute = FakeExecute()

    state = await _run(decide, execute)

    assert execute.calls == []
    assert state["stop_reason"] == "TOOL_BUDGET_EXCEEDED"


# --- 즉시 종료 ---


async def test_Spring의_TOOL_BUDGET_EXCEEDED는_즉시_종료한다() -> None:
    """Spring이 429 TOOL_BUDGET_EXCEEDED를 주면 더 판단하지 않는다.

    Spring도 한도를 따로 센다.
    막는 사고: 서버가 한도 초과라고 했는데 AI가 계속 호출하는 것.
    """
    decide = FakeDecide(repeat=_READ)
    execute = FakeExecute(ToolError(429, "TOOL_BUDGET_EXCEEDED", "한도 초과"))

    state = await _run(decide, execute)

    assert state["stop_reason"] == "TOOL_BUDGET_EXCEEDED"
    assert len(execute.calls) == 1
    assert len(decide.states) == 1
    assert "TOOL_BUDGET_EXCEEDED" in _outputs(state)["call_1"]


async def test_쓰기_결과를_모르면_TOOL_RESULT_UNKNOWN으로_끝낸다() -> None:
    """ToolResultUnknownError 뒤에는 판단도 실행도 하지 않는다.

    막는 사고: 이미 반영됐을 수 있는 쓰기를 모델이 새 step(새 멱등키)으로 다시 해 중복되는 것.
    """
    decide = FakeDecide(repeat=_WRITE)
    execute = FakeExecute(ToolResultUnknownError("불명"))

    state = await _run(decide, execute)

    assert state["stop_reason"] == "TOOL_RESULT_UNKNOWN"
    assert len(execute.calls) == 1
    assert len(decide.states) == 1


# --- step ---


async def test_step은_읽기와_쓰기에_걸쳐_겹치지_않는다() -> None:
    """멱등키가 step에서 나오므로 한 실행의 모든 도구 호출은 step이 다르고 증가한다.

    막는 사고: 읽기와 쓰기를 따로 세어 두 호출의 멱등키가 같아지는 것.
    """
    decide = FakeDecide(_READ, _WRITE, _READ, _WRITE, _READ)
    execute = FakeExecute()

    await _run(decide, execute)

    assert len(execute.steps) == 5
    assert execute.steps == sorted(set(execute.steps))


async def test_같은_선택_순서는_같은_step을_만든다() -> None:
    """step은 실행 상태에서만 나오므로 그래프를 새로 만들어 반복해도 같다.

    막는 사고: 시간이나 난수로 step을 만들어 재실행할 때 멱등키가 달라지는 것.
    """
    first, second = FakeExecute(), FakeExecute()

    await _run(FakeDecide(_READ, _WRITE, _WRITE), first)
    await _run(FakeDecide(_READ, _WRITE, _WRITE), second)

    assert len(first.steps) == 3
    assert first.steps == second.steps


# --- 체크포인트와 재개 ---


# 아래 두 클래스는 '저장한 뒤에 실행하는가'를 확인하는 장치다
class SlowSaver(InMemorySaver):
    """저장을 늦춰, 동기 저장(durability="sync")이 아니면 실행이 저장을 앞지르게 한다."""

    async def aput(self, *args: Any, **kwargs: Any) -> Any:
        await asyncio.sleep(0.05)
        return await super().aput(*args, **kwargs)

    async def aput_writes(self, *args: Any, **kwargs: Any) -> None:
        await asyncio.sleep(0.05)
        await super().aput_writes(*args, **kwargs)


class CheckpointProbe(FakeExecute):
    """실행되는 순간에 저장돼 있는 체크포인트 값을 읽어 둔다."""

    def __init__(self, *results: Any) -> None:
        super().__init__(*results)
        self.graph: Any = None
        self.saved: list[str] = []

    async def __call__(self, name: str, payload: dict[str, Any], **kwargs: Any) -> Any:
        snapshot = await self.graph.aget_state(
            {"configurable": {"thread_id": _THREAD_ID}}
        )
        self.saved.append(repr(snapshot.values))
        return await super().__call__(name, payload, **kwargs)


async def test_start_run은_도구_선택을_저장한_뒤_실행한다() -> None:
    """execute가 불릴 때 그 도구 선택은 이미 체크포인트에 있다.

    저장이 실행보다 늦으면, 실행 중 끊겼을 때 어떤 도구를 불렀는지 기록이 없다.
    막는 사고: 재개 때 모델이 다시 판단해 다른 내용으로 쓰기를 또 하는 것.
    """
    execute = CheckpointProbe()
    execute.graph = _build(FakeDecide(_WRITE, _WRITE), execute, SlowSaver())

    await _start(execute.graph)

    assert len(execute.saved) == 2
    assert "call_1" in execute.saved[0]
    assert "call_2" in execute.saved[1]


async def test_resume_run도_도구_선택을_저장한_뒤_실행한다() -> None:
    """재개한 실행에서도 새 도구 선택을 저장하고 나서 실행한다.

    막는 사고: 처음 시작에만 동기 저장을 걸고 재개에는 빠뜨리는 것.
    """
    execute = CheckpointProbe(Crash())
    execute.graph = _build(FakeDecide(_WRITE, _WRITE), execute, SlowSaver())
    with pytest.raises(Crash):
        await _start(execute.graph)

    await _resume(execute.graph)

    assert len(execute.saved) == 3
    assert "call_2" in execute.saved[2]


async def test_재개하면_다시_판단하지_않고_같은_도구를_같은_step으로_실행한다() -> None:
    """실행 중 끊긴 뒤 재개하면 저장한 선택을 같은 step(같은 멱등키)으로 실행한다.

    흐름: 1번째 호출(읽기) 성공 -> 2번째(쓰기)에서 죽음 -> 재개하면 2번째를 다시 실행한다.
    막는 사고: 재개가 새 판단이나 새 멱등키를 만들어 같은 메시지가 두 번 가는 것.
    """
    saver = InMemorySaver()
    before = FakeExecute(None, Crash())
    with pytest.raises(Crash):
        await _start(_build(FakeDecide(_READ, _WRITE), before, saver))

    # 프로세스가 다시 뜬 상황이라 그래프와 Fake를 새로 만든다
    decide, after = FakeDecide(_WRITE, first_no=3), FakeExecute()
    state = await _resume(_build(decide, after, saver))

    assert after.calls[0] == before.calls[1]
    assert len(after.calls) == 2
    # 재개 뒤의 첫 판단은 끊긴 호출의 결과를 본 다음이다
    assert _response_of(decide.states[0]["input_items"][-1])["id"] == "call_2"
    assert after.steps[1] > after.steps[0] > before.steps[0]
    assert state["stop_reason"] == "COMPLETED"
    assert state["tool_call_count"] == 3
    assert state["write_call_count"] == 2
    assert list(_outputs(state)) == ["call_1", "call_2", "call_3"]


async def test_재개해도_한도_카운터는_이어진다() -> None:
    """재개는 새 실행이 아니므로 끊기기 전에 쓴 쓰기 횟수를 유지한다.

    흐름: 쓰기 2번 성공, 3번째에서 죽음 -> 재개는 3번째만 실행하고 4번째는 거절한다.
    막는 사고: 끊고 재개할 때마다 한도가 새로 생기는 것.
    """
    saver = InMemorySaver()
    before = FakeExecute(None, None, Crash())
    with pytest.raises(Crash):
        await _start(_build(FakeDecide(repeat=_WRITE), before, saver))

    after = FakeExecute()
    state = await _resume(_build(FakeDecide(repeat=_WRITE, first_no=4), after, saver))

    assert len(after.calls) == 1
    assert state["stop_reason"] == "TOOL_BUDGET_EXCEEDED"


async def test_끝난_실행을_재개해도_다시_실행하지_않는다() -> None:
    """재개 요청이 반복돼도 중복 효과가 없다.

    막는 사고: 재개 요청 재전송으로 쓰기가 반복되는 것.
    """
    decide, execute = FakeDecide(_WRITE), FakeExecute()
    graph = _build(decide, execute)
    await _start(graph)

    state = await _resume(graph)

    assert len(execute.calls) == 1
    assert len(decide.states) == 2
    assert state["stop_reason"] == "COMPLETED"


async def test_같은_thread의_새_start_run은_카운터가_0이다() -> None:
    """한도는 실행 단위라서 앞 실행이 다 써도 새 실행은 0에서 시작한다.

    막는 사고: 같은 방의 앞 실행이 한도를 다 쓰면 그 방의 에이전트가 계속 멈추는 것.
    """
    saver = InMemorySaver()
    first = await _start(_build(FakeDecide(repeat=_WRITE), FakeExecute(), saver))
    assert first["stop_reason"] == "TOOL_BUDGET_EXCEEDED"

    decide, execute = FakeDecide(_WRITE, first_no=100), FakeExecute()
    state = await _start(_build(decide, execute, saver), run_id="102")

    assert decide.states[0]["tool_call_count"] == 0
    assert decide.states[0]["write_call_count"] == 0
    assert len(execute.calls) == 1
    assert execute.calls[0]["run_id"] == "102"
    assert state["tool_call_count"] == 1
    assert state["write_call_count"] == 1
    assert state["stop_reason"] == "COMPLETED"


async def test_같은_thread의_새_start_run은_이전_input_items를_잇지_않는다() -> None:
    """방별 기억 누적은 범위 밖이라 새 실행의 첫 판단은 앞 실행의 이력을 보지 않는다.

    막는 사고: 저장된 이전 대화가 새 실행의 모델 입력으로 섞이는 것.
    """
    saver = InMemorySaver()
    await _start(_build(FakeDecide(_WRITE), FakeExecute(), saver))

    decide = FakeDecide(first_no=100)
    state = await _start(_build(decide, FakeExecute(), saver), run_id="102")

    assert decide.states[0]["input_items"] == []
    assert state["input_items"] == decide.choices[0].output_items


@pytest.mark.parametrize("finished", [True, False], ids=["끝난_실행", "끊긴_실행"])
async def test_같은_thread에_이미_있는_run_id로_start_run하면_거절한다(
    finished: bool,
) -> None:
    """끊긴 실행은 재개로만 잇는다. 같은 run_id로 다시 시작하면 step과 멱등키가 겹친다.

    막는 사고: 같은 run_id와 step 1부터의 멱등키가 다시 만들어져, Spring이 409를 내거나
    새 요청을 이전 요청의 재전송으로 여기는 것.
    """
    saver = InMemorySaver()
    if finished:
        await _start(_build(FakeDecide(_WRITE), FakeExecute(), saver))
    else:
        with pytest.raises(Crash):
            await _start(_build(FakeDecide(_WRITE), FakeExecute(Crash()), saver))
    decide, execute = FakeDecide(_WRITE, first_no=2), FakeExecute()

    with pytest.raises(ValueError):
        await _start(_build(decide, execute, saver))

    assert decide.states == []
    assert execute.calls == []


async def test_앞선_실행의_run_id로_start_run해도_거절한다() -> None:
    """다른 실행이 끼어든 뒤라도 그 thread에서 쓴 run_id는 다시 시작할 수 없다.

    막는 사고: 마지막 run_id만 비교해 더 이전 실행의 중복을 놓치는 것.
    """
    saver = InMemorySaver()
    await _start(_build(FakeDecide(_WRITE), FakeExecute(), saver))
    await _start(_build(FakeDecide(_WRITE), FakeExecute(), saver), run_id="102")
    decide, execute = FakeDecide(_WRITE, first_no=3), FakeExecute()

    with pytest.raises(ValueError):
        await _start(_build(decide, execute, saver))

    assert decide.states == []
    assert execute.calls == []


async def test_다른_thread에서는_같은_run_id로_시작할_수_있다() -> None:
    """run_id 중복 검사는 그 thread의 체크포인트만 본다.

    막는 사고: 검사 범위를 잘못 넓혀 다른 thread의 정상 시작을 막는 것.
    """
    saver = InMemorySaver()
    await _start(_build(FakeDecide(_WRITE), FakeExecute(), saver))
    decide, execute = FakeDecide(_WRITE, first_no=2), FakeExecute()

    state = await _start(
        _build(decide, execute, saver), thread_id="room:7:private:3"
    )

    assert state["stop_reason"] == "COMPLETED"
    assert len(execute.calls) == 1


# --- 시작·재개 거절 ---


@pytest.mark.parametrize(
    "overrides",
    [
        {"run_id": ""},
        {"room_id": ""},
        {"thread_id": ""},
        {"thread_id": "room:8"},
        {"thread_id": "room:70"},
        {"thread_id": "room:8:private:3"},
        {"thread_id": "room:7:private:"},
        {"thread_id": "7"},
    ],
    ids=lambda o: "_".join(f"{k}={v!r}" for k, v in o.items()),
)
async def test_start_run은_빠진_ID와_thread_불일치를_거절한다(
    overrides: dict[str, str],
) -> None:
    """run_id·room_id가 비었거나 thread_id가 그 방의 것이 아니면 판단 전에 ValueError다.

    "room:70"처럼 앞글자만 같은 값도 거절해야 한다.
    막는 사고: 한 방의 실행이 다른 방의 저장 상태를 읽고 덮어쓰는 것.
    """
    decide, execute = FakeDecide(_WRITE), FakeExecute()

    with pytest.raises(ValueError):
        await _start(_build(decide, execute), **overrides)

    assert decide.states == []
    assert execute.calls == []


async def test_그_방의_1대1_thread는_받는다() -> None:
    """room:{id}:private:{memberId}는 그 방의 thread다.

    막는 사고: 위의 거절 규칙이 지나쳐 1:1 대화를 처리하지 못하는 것.
    """
    decide, execute = FakeDecide(_WRITE), FakeExecute()

    state = await _start(_build(decide, execute), thread_id="room:7:private:3")

    assert state["stop_reason"] == "COMPLETED"
    assert len(execute.calls) == 1


@pytest.mark.parametrize(
    "overrides",
    [
        {"run_id": "999"},
        {"run_id": ""},
        {"thread_id": "room:8"},
        {"thread_id": "room:7:private:3"},
    ],
    ids=["다른_run_id", "빈_run_id", "다른_방_thread", "다른_1대1_thread"],
)
async def test_resume_run은_다른_실행의_재개를_거절한다(
    overrides: dict[str, str],
) -> None:
    """run_id가 다르거나 그 실행의 체크포인트가 없는 thread면 실행 없이 ValueError다.

    막는 사고: 잘못된 ID의 재개 요청이 남의 대기 중인 쓰기를 실행하는 것.
    """
    saver = InMemorySaver()
    with pytest.raises(Crash):
        await _start(_build(FakeDecide(_WRITE), FakeExecute(Crash()), saver))
    decide, execute = FakeDecide(first_no=2), FakeExecute()
    graph = _build(decide, execute, saver)

    with pytest.raises(ValueError):
        await _resume(graph, **overrides)

    assert decide.states == []
    assert execute.calls == []
    # 거절이 원래 실행의 체크포인트를 망가뜨리지 않는다
    state = await _resume(graph)
    assert len(execute.calls) == 1
    assert state["stop_reason"] == "COMPLETED"


# --- openapi 도구 입력 ---


# 선택 필드가 있는 도구 인자 모델(docstring 대신 # 주석)
class OptionalArgs(BaseModel):
    member_id: str = Field(alias="memberId")
    note: str | None = None
    due_date: str | None = Field(default=None, alias="dueDate")


async def test_값이_None인_선택_필드는_payload에서_키를_뺀다() -> None:
    """openapi 도구 입력에는 nullable 필드가 없으므로 null을 보내지 않는다.

    막는 사고: "note": null이 그대로 전달되어 Spring의 입력 검증에 걸리는 것.
    """
    from app.graphs.team_manager import build_team_manager_graph

    tool = ToolSpec(
        name="get_workload",
        description="업무량을 조회한다",
        args_model=OptionalArgs,
        is_write=False,
    )
    # 모델은 선택 필드를 null로 채워 보낼 수 있다
    decide = FakeDecide(
        ("get_workload", {"memberId": "3", "note": None, "dueDate": None})
    )
    execute = FakeExecute()
    graph = build_team_manager_graph(
        decide=decide, tools=[tool], execute=execute, checkpointer=InMemorySaver()
    )

    await _start(graph)

    assert [c["payload"] for c in execute.calls] == [{"memberId": "3"}]


# --- 인자 검증 실패 안내 (#34): 모델이 고칠 수 있게 필드를 알려 주되 입력값은 담지 않는다 ---

_SECRET = "SENTINEL_REPLY_TEXT"


async def _reject_vote(args: dict[str, Any]) -> tuple[str, FakeExecute]:
    """실제 create_reassign_vote 인자 모델로 한 번 거절시키고 도구 결과 문자열을 돌려준다."""
    from app.graphs.team_manager import build_team_manager_graph
    from app.tools.registry import TOOLS

    execute = FakeExecute()
    graph = build_team_manager_graph(
        decide=FakeDecide(("create_reassign_vote", args)),
        tools=[TOOLS["create_reassign_vote"]],
        execute=execute,
        checkpointer=InMemorySaver(),
    )
    state = await _start(graph)
    return _outputs(state)["call_1"], execute


def _bad_vote(*options: dict[str, Any]) -> dict[str, Any]:
    return {"taskId": "1", "closesAt": "2026-12-15T12:00:00Z", "options": list(options)}


_POSTPONE = {"label": "연장", "action": "POSTPONE", "newDueAt": "2026-12-18T09:00:00Z"}
_HANDOVER = {"label": "변경", "action": "HANDOVER", "targetMemberId": "11"}
_REDUCE = {"label": "축소", "action": "REDUCE_SCOPE",
           "remainingStepIds": ["1"], "newStepTexts": ["정리"]}


async def test_인자_오류_결과에_필드_경로와_검증_메시지를_담는다() -> None:
    reduce_without_texts = {k: v for k, v in _REDUCE.items() if k != "newStepTexts"}

    output, execute = await _reject_vote(_bad_vote(_POSTPONE, _HANDOVER, reduce_without_texts))

    error = json.loads(output)["error"]
    assert error["code"] == "TOOL_ARGS_INVALID"
    (field,) = error["fields"]
    assert field["field"] == "options.2"
    assert "빠진 필드: newStepTexts" in field["message"]
    assert execute.calls == []


async def test_형식이_깨진_값은_경로만_알리고_값은_담지_않는다() -> None:
    """실모델이 보낸 모양: "null" 문자열과 HTML 조각이 섞인 ID."""
    output, _ = await _reject_vote(_bad_vote(
        {**_POSTPONE, "newDueAt": _SECRET},
        {**_HANDOVER, "targetMemberId": f"null<span>{_SECRET}</span>"},
        {**_REDUCE, "remainingStepIds": ["1", f"2<{_SECRET}>"]},
    ))

    fields = {f["field"]: f["message"] for f in json.loads(output)["error"]["fields"]}
    assert set(fields) == {"options.0.newDueAt", "options.1.targetMemberId",
                           "options.2.remainingStepIds.1"}
    time_message = "offset을 포함한 ISO 8601 시각이어야 합니다. 해당 없는 필드면 키 자체를 생략합니다"
    id_message = "값의 형식이 틀렸습니다. ID는 도구 결과의 숫자 문자열을 그대로 쓰고, 글은 비워 두지 않습니다"
    assert fields == {
        "options.0.newDueAt": time_message,
        "options.1.targetMemberId": id_message,
        "options.2.remainingStepIds.1": id_message,
    }
    assert _SECRET not in output
    assert "span" not in output


@pytest.mark.parametrize("args", [
    {_SECRET: 1, "taskId": "1", "options": [{_SECRET: _SECRET}]},
    _bad_vote({**_POSTPONE, "action": _SECRET}, _HANDOVER, _REDUCE),
    _bad_vote({**_POSTPONE, "label": [_SECRET]}, _HANDOVER, _REDUCE),
    {"options": _SECRET},
], ids=["모르는_키", "enum", "타입", "객체_자리"])
async def test_모델이_보낸_키와_값은_결과와_로그에_남지_않는다(
    args: dict[str, Any], caplog: pytest.LogCaptureFixture
) -> None:
    """키 이름도 모델 출력이다. 답장 글이 섞여 들어와도 되돌려 쓰거나 로그에 남기지 않는다."""
    caplog.set_level("DEBUG", logger="app")

    output, _ = await _reject_vote(args)

    assert json.loads(output)["error"]["fields"]
    assert _SECRET not in output
    assert _SECRET not in caplog.text


async def test_인자_오류_결과는_길이와_개수에_상한이_있다() -> None:
    bad = {**_REDUCE, "remainingStepIds": ["x"] * 500,
           **{f"{_SECRET}{n}": n for n in range(100)}}

    output, _ = await _reject_vote(_bad_vote(_POSTPONE, _HANDOVER, bad))

    fields = json.loads(output)["error"]["fields"]
    assert len(fields) == 8
    assert all(len(f["field"]) <= 100 and len(f["message"]) <= 200 for f in fields)
    assert len(output) < 3000


async def test_거절된_투표를_고쳐_다시_부르면_실행한다() -> None:
    """안내를 받은 모델이 인자를 고치면 같은 실행에서 투표가 만들어진다."""
    from app.graphs.team_manager import build_team_manager_graph
    from app.tools.registry import TOOLS

    broken = {k: v for k, v in _REDUCE.items() if k != "newStepTexts"}
    execute = FakeExecute()
    graph = build_team_manager_graph(
        decide=FakeDecide(
            ("create_reassign_vote", _bad_vote(_POSTPONE, _HANDOVER, broken)),
            ("create_reassign_vote", _bad_vote(_POSTPONE, _HANDOVER, _REDUCE)),
        ),
        tools=[TOOLS["create_reassign_vote"]],
        execute=execute,
        checkpointer=InMemorySaver(),
    )

    state = await _start(graph)

    outputs = _outputs(state)
    assert "TOOL_ARGS_INVALID" in outputs["call_1"]
    assert json.loads(outputs["call_2"]) == {"ok": True}
    assert execute.names == ["create_reassign_vote"]
    assert execute.steps == [2]
    assert state["write_call_count"] == 2
    assert state["stop_reason"] == "COMPLETED"


async def test_평평한_투표_인자는_Spring에_vote로_감싼_본문으로_간다() -> None:
    """계약 고정: Spring ReassignVoteRequest(runId, roomId, vote{taskId, closesAt, options}, reasonSummary).

    그래프와 실제 SpringToolClient를 이어 HTTP 본문을 그대로 본다. Spring은 모르는 필드를 400으로 거절한다.
    """
    from app.graphs.team_manager import build_team_manager_graph
    from app.tools.client import SpringToolClient
    from app.tools.registry import TOOLS

    bodies: list[dict[str, Any]] = []

    def spring(request: httpx.Request) -> httpx.Response:
        assert request.url.path == "/internal/v1/tools/create_reassign_vote"
        bodies.append(json.loads(request.content))
        return httpx.Response(200, json={"voteId": "1"})

    args = {**_bad_vote(_POSTPONE, _HANDOVER, _REDUCE), "reasonSummary": "마감이 가깝습니다"}
    async with httpx.AsyncClient(transport=httpx.MockTransport(spring)) as http:
        client = SpringToolClient(http=http, base_url="http://spring.test", service_token="t")
        graph = build_team_manager_graph(
            decide=FakeDecide(("create_reassign_vote", args)),
            tools=[TOOLS["create_reassign_vote"]],
            execute=client.call_tool,
            checkpointer=InMemorySaver(),
        )
        state = await _start(graph)

    (body,) = bodies
    assert body == {
        "runId": state["run_id"],
        "roomId": state["room_id"],
        "vote": {"taskId": "1", "closesAt": "2026-12-15T12:00:00Z",
                 "options": [_POSTPONE, _HANDOVER, _REDUCE]},
        "reasonSummary": "마감이 가깝습니다",
    }


# ───────────────────────── 승인 대기 interrupt와 재개 (#51 Task 4) ─────────────────────────
#
# interrupt는 "여기서 멈추고 사람의 답을 기다린다"는 LangGraph의 기능이다. 멈춘 상태는 체크포인트에
# 저장되므로, 서버가 다시 떠서 그래프 객체가 새로 만들어져도 같은 checkpointer로 이어 갈 수 있다.
# 흐름: review_proposal이 passed → [request_approval(A108)] → [wait_approval(interrupt)] → 재개 → decide
# 노드를 둘로 나눈 이유: 재개하면 interrupt를 낸 노드를 처음부터 다시 실행하므로, A108을 같은 노드에
# 두면 승인 대기 요청이 다시 나간다. 그래서 request_approval은 별도 노드다.

_COMPLAINT_THREAD = "room:7:private:3:complaint:5"
_OTHER_COMPLAINT_THREAD = "room:7:private:3:complaint:6"
_PROPOSAL = {"proposalId": "41", "version": 2, "contentHash": "a" * 64}
_REVIEW_ARGS = {"text": "마감 이틀 전에 진행 상황을 공유한다", "options": ["찬성", "반대"]}
_REVIEW = ("review_proposal", _REVIEW_ARGS)
_VOTE = ("create_rule_vote", {})
_APPROVED_TEXT = "제보자가 승인했고 게시 시각이 되었습니다."


def _review_result(*, passed: bool = True) -> dict[str, Any]:
    """ComplaintExecute가 review_proposal로 돌려주는 모양."""
    return {
        "passed": passed,
        "failureReasons": [] if passed else ["특정인을 떠올리게 하는 표현이 있습니다"],
        "proposal": dict(_PROPOSAL),
    }


class FakeApproval:
    """ComplaintExecute.request_approval(A108)의 대역. 호출을 기록한다.

    result가 예외 객체면 던진다. 기본 응답은 승인 대기에 들어간 Approval(PENDING)이다.
    """

    def __init__(self, result: Any = None) -> None:
        self._result = result if result is not None else {
            "id": "9", "proposalVersion": 2, "status": "PENDING"
        }
        self.calls: list[dict[str, Any]] = []

    async def __call__(self, proposal: dict[str, Any], *, run_id: str, room_id: str) -> Any:
        self.calls.append({"proposal": copy.deepcopy(proposal), "run_id": run_id, "room_id": room_id})
        if isinstance(self._result, Exception):
            raise self._result
        return self._result


def _build_complaint(
    decide: Any, execute: Any, checkpointer: Any, approval: Any
) -> Any:
    """COMPLAINT_BATCH 허용 도구와 승인 요청 함수를 꽂은 그래프. 같은 saver로 새로 만들면 '재시작'이다."""
    from app.graphs.team_manager import build_team_manager_graph
    from app.tools.registry import tools_for

    return build_team_manager_graph(
        decide=decide,
        tools=tools_for("COMPLAINT_BATCH"),
        execute=execute,
        checkpointer=checkpointer,
        request_approval=approval,
    )


async def _start_complaint(
    graph: Any, *, run_id: str = _RUN_ID, thread_id: str = _COMPLAINT_THREAD
) -> Any:
    return await _start(graph, run_id=run_id, thread_id=thread_id)


async def _resume_approval(
    graph: Any, *, run_id: str = _RUN_ID, thread_id: str = _COMPLAINT_THREAD
) -> Any:
    from app.graphs.team_manager import resume_approval

    return await resume_approval(graph, run_id=run_id, thread_id=thread_id)


async def test_검토를_통과하면_A108을_부르고_INTERRUPTED로_멈춘다() -> None:
    """수용 기준: 검토 통과 뒤 제보자 승인을 기다린다. 멈춘 뒤에는 모델을 더 부르지 않는다."""
    saver, approval = InMemorySaver(), FakeApproval()
    # 두 번째 선택(create_rule_vote)이 준비돼 있어도 멈춘 뒤에는 쓰이면 안 된다
    decide = FakeDecide(_REVIEW, _VOTE)
    execute = FakeExecute(_review_result())
    graph = _build_complaint(decide, execute, saver, approval)

    state = await _start_complaint(graph)

    assert state["stop_reason"] == "INTERRUPTED"
    assert state["proposal"] == _PROPOSAL
    assert execute.names == ["review_proposal"]
    assert len(decide.states) == 1  # 멈춘 뒤 모델 호출 없음
    # A108은 검토를 통과한 제안 그대로, 이 실행의 run_id·room_id로 한 번만 부른다
    assert approval.calls == [{"proposal": _PROPOSAL, "run_id": _RUN_ID, "room_id": _ROOM_ID}]
    snapshot = await graph.aget_state({"configurable": {"thread_id": _COMPLAINT_THREAD}})
    assert snapshot.next == ("wait_approval",)  # 재개하면 이 노드부터 이어진다


async def test_재개하면_새_그래프에서도_create_rule_vote를_부르고_COMPLETED() -> None:
    """수용 기준: 재시작 뒤 같은 checkpointer로 재개된다. A108은 총 1번이다."""
    saver, approval = InMemorySaver(), FakeApproval()
    first = _build_complaint(FakeDecide(_REVIEW), FakeExecute(_review_result()), saver, approval)
    await _start_complaint(first)

    # 프로세스가 다시 뜬 상황: 그래프도 모델 대역도 도구 실행기도 새 객체, 저장소만 같다
    decide, execute = FakeDecide(_VOTE, None), FakeExecute()
    second = _build_complaint(decide, execute, saver, approval)
    state = await _resume_approval(second)

    assert state["stop_reason"] == "COMPLETED"
    assert execute.names == ["create_rule_vote"]
    assert len(approval.calls) == 1  # 재개가 A108을 다시 부르지 않는다
    # 재개한 판단은 승인 사실을 입력으로 받는다(사용자 항목 하나)
    last = decide.states[0]["input_items"][-1]
    assert last["role"] == "user"
    assert last["parts"] == [{"text": _APPROVED_TEXT}]
    # 카운터와 step은 이어진다: review_proposal이 1, create_rule_vote가 2
    assert execute.steps == [2]


@pytest.mark.parametrize("review_result", [
    _review_result(passed=False),
    ToolError(409, "INVALID_STATE", "근거가 부족합니다"),
], ids=["검토_불통과", "검토_오류"])
async def test_검토_실패면_A108도_interrupt도_없다(review_result: Any) -> None:
    """검토를 통과하지 못한 제안은 승인 대기에 올리지 않는다. 모델이 다음 판단을 한다."""
    approval = FakeApproval()
    decide = FakeDecide(_REVIEW, None)
    graph = _build_complaint(decide, FakeExecute(review_result), InMemorySaver(), approval)

    state = await _start_complaint(graph)

    assert state["stop_reason"] == "COMPLETED"
    assert approval.calls == []
    assert len(decide.states) == 2  # 결과를 보고 한 번 더 판단했다
    snapshot = await graph.aget_state({"configurable": {"thread_id": _COMPLAINT_THREAD}})
    assert snapshot.next == ()


@pytest.mark.parametrize("approval_result", [
    ToolError(409, "INVALID_STATE", "검토를 통과한 제안이 아닙니다"),
    {"id": "9", "proposalVersion": 2, "status": "APPROVED"},
    {"id": "9", "proposalVersion": 2, "status": "EXPIRED"},
], ids=["A108_거절", "이미_승인", "만료"])
async def test_A108이_거절되거나_PENDING이_아니면_모델_호출_없이_COMPLETED로_끝난다(
    approval_result: Any,
) -> None:
    """승인 대기에 들어가지 못했다. 모델이 passed:true를 승인으로 오해해 게시를 시도하지 못하게
    모델을 다시 부르지 않고 끝낸다(멈추면 재개할 사람도 없다)."""
    approval = FakeApproval(approval_result)
    decide = FakeDecide(_REVIEW, _VOTE)
    execute = FakeExecute(_review_result())
    graph = _build_complaint(decide, execute, InMemorySaver(), approval)

    state = await _start_complaint(graph)

    assert state["stop_reason"] == "COMPLETED"
    assert len(approval.calls) == 1
    assert len(decide.states) == 1  # 모델 재호출 없음
    assert execute.names == ["review_proposal"]  # create_rule_vote 시도 없음
    snapshot = await graph.aget_state({"configurable": {"thread_id": _COMPLAINT_THREAD}})
    assert snapshot.next == ()


class _FailOnce:
    """처음 부르면 예외를 내고, 그 뒤에는 안쪽 decide에 맡기는 판단 대역(재개 중 LLM 실패 재현)."""

    def __init__(self, inner: Any) -> None:
        self._inner = inner
        self.failed = False

    async def __call__(self, state: Any) -> Any:
        if not self.failed:
            self.failed = True
            raise RuntimeError("LLM 실패")
        return await self._inner(state)


async def test_재개_중_LLM이_실패해도_같은_run_id로_다시_재개하면_create_rule_vote까지_간다() -> None:
    saver, approval = InMemorySaver(), FakeApproval()
    first = _build_complaint(FakeDecide(_REVIEW), FakeExecute(_review_result()), saver, approval)
    await _start_complaint(first)

    inner, execute = FakeDecide(_VOTE, None), FakeExecute()
    graph = _build_complaint(_FailOnce(inner), execute, saver, approval)
    with pytest.raises(RuntimeError):
        await _resume_approval(graph)
    snapshot = await graph.aget_state({"configurable": {"thread_id": _COMPLAINT_THREAD}})
    assert snapshot.next == ("decide",)  # 승인 안내가 저장된 채 판단 직전에 멈췄다

    state = await _resume_approval(graph)  # 같은 run_id로 다시

    assert state["stop_reason"] == "COMPLETED"
    assert execute.names == ["create_rule_vote"]
    assert len(approval.calls) == 1
    assert inner.states[0]["input_items"][-1]["parts"] == [{"text": _APPROVED_TEXT}]


async def test_승인_안내가_없는_decide_대기_thread의_재개는_RunConflictError() -> None:
    """검토 불통과 뒤 모델 실패로 decide에서 멈춘 thread는 승인된 적이 없으므로 재개할 수 없다."""
    from app.graphs.team_manager import RunConflictError

    saver, approval = InMemorySaver(), FakeApproval()
    graph = _build_complaint(
        _FailOnceAfter(FakeDecide(_REVIEW, None), after=1),
        FakeExecute(_review_result(passed=False)), saver, approval,
    )
    with pytest.raises(RuntimeError):
        await _start_complaint(graph)
    snapshot = await graph.aget_state({"configurable": {"thread_id": _COMPLAINT_THREAD}})
    assert snapshot.next == ("decide",)

    with pytest.raises(RunConflictError):
        await _resume_approval(graph)
    assert approval.calls == []


class _FailOnceAfter:
    """앞의 after번은 안쪽 decide에 맡기고, 그다음 한 번만 예외를 낸다."""

    def __init__(self, inner: Any, *, after: int) -> None:
        self._inner, self._after, self._n = inner, after, 0

    async def __call__(self, state: Any) -> Any:
        self._n += 1
        if self._n == self._after + 1:
            raise RuntimeError("LLM 실패")
        return await self._inner(state)


async def test_재개는_기대한_제안이_체크포인트와_다르면_RunConflictError() -> None:
    from app.graphs.team_manager import RunConflictError, resume_approval

    saver, approval = InMemorySaver(), FakeApproval()
    graph = _build_complaint(FakeDecide(_REVIEW, _VOTE, None), FakeExecute(_review_result()), saver, approval)
    await _start_complaint(graph)

    with pytest.raises(RunConflictError):
        await resume_approval(
            graph, run_id=_RUN_ID, thread_id=_COMPLAINT_THREAD,
            expected_proposal={"proposalId": "41", "version": 3, "contentHash": "a" * 64},
        )
    ok = await resume_approval(
        graph, run_id=_RUN_ID, thread_id=_COMPLAINT_THREAD,
        expected_proposal={"proposalId": "41", "version": 2, "contentHash": "a" * 64},
    )
    assert ok["stop_reason"] == "COMPLETED"


async def test_다른_고충_thread의_실행은_대기_상태를_건드리지_않는다() -> None:
    """같은 제보자의 다른 고충은 thread가 달라 서로의 승인 대기를 덮어쓰거나 재개하지 않는다."""
    saver, approval = InMemorySaver(), FakeApproval()
    graph_a = _build_complaint(FakeDecide(_REVIEW), FakeExecute(_review_result()), saver, approval)
    graph_b = _build_complaint(
        FakeDecide(_REVIEW, _VOTE, None), FakeExecute(_review_result()), saver, approval
    )
    await _start_complaint(graph_a, run_id="101")
    state_b = await _start_complaint(graph_b, run_id="102", thread_id=_OTHER_COMPLAINT_THREAD)
    assert state_b["stop_reason"] == "INTERRUPTED"

    # B를 재개해 끝내도 A는 그대로 대기 중이다
    assert (await _resume_approval(
        graph_b, run_id="102", thread_id=_OTHER_COMPLAINT_THREAD
    ))["stop_reason"] == "COMPLETED"
    snapshot_a = await graph_a.aget_state({"configurable": {"thread_id": _COMPLAINT_THREAD}})
    assert snapshot_a.next == ("wait_approval",)
    assert snapshot_a.values["run_id"] == "101"
    # B의 run_id로는 A를 재개할 수 없다
    from app.graphs.team_manager import RunConflictError

    with pytest.raises(RunConflictError):
        await _resume_approval(graph_a, run_id="102")
    # A는 자기 run_id로 여전히 재개된다
    assert (await _resume_approval(graph_a, run_id="101"))["stop_reason"] == "COMPLETED"


async def test_대기_중이_아닌_thread의_재개는_RunConflictError() -> None:
    """저장된 실행이 없거나, 이미 끝났거나, run_id가 다르면 재개하지 않고 409 대상으로 알린다."""
    from app.graphs.team_manager import RunConflictError

    saver, approval = InMemorySaver(), FakeApproval()
    # 1) 저장된 실행이 없는 thread
    empty = _build_complaint(FakeDecide(), FakeExecute(), saver, approval)
    with pytest.raises(RunConflictError):
        await _resume_approval(empty)

    # 2) 승인 대기에 들어간 적 없이 끝난 실행(검토 불통과)
    finished = _build_complaint(
        FakeDecide(_REVIEW, None), FakeExecute(_review_result(passed=False)), saver, approval
    )
    await _start_complaint(finished, run_id="101")
    with pytest.raises(RunConflictError):
        await _resume_approval(finished, run_id="101")

    # 3) 승인 대기 중이지만 run_id가 다름. 그 뒤에도 맞는 run_id로는 재개된다
    waiting_thread = _OTHER_COMPLAINT_THREAD
    waiting = _build_complaint(
        FakeDecide(_REVIEW, _VOTE, None), FakeExecute(_review_result()), saver, approval
    )
    await _start_complaint(waiting, run_id="201", thread_id=waiting_thread)
    with pytest.raises(RunConflictError):
        await _resume_approval(waiting, run_id="999", thread_id=waiting_thread)
    assert (await _resume_approval(
        waiting, run_id="201", thread_id=waiting_thread
    ))["stop_reason"] == "COMPLETED"

    # 4) 이미 재개해서 끝난 실행을 한 번 더 재개
    with pytest.raises(RunConflictError):
        await _resume_approval(waiting, run_id="201", thread_id=waiting_thread)
    assert len(approval.calls) == 1
