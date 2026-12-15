"""팀 매니저 그래프: 판단(decide) → 실행(execute) 반복.

한도(도구 8회·쓰기 3회)는 모델이 아니라 그래프 상태로 센다. 판단과 실행을 다른 노드로
나누고 durability="sync"로 저장해, 실행 도중 끊겨도 저장된 선택을 같은 step으로 재개한다.

── LangGraph를 처음 본다면 ──
"그래프"는 작업 순서도다. 상자 하나가 "노드"(함수), 화살표가 "엣지"(다음에 갈 곳)다.
모든 노드는 "상태(state)"라는 공용 딕셔너리를 읽고, 바꿀 칸만 돌려준다.

    START → [decide: AI가 도구를 고름] ──고른 게 있으면──→ [execute: 도구 실행]
                  ↑            │                                 │
                  │            └─고른 게 없으면→ END             │
                  └──────────── 계속할 수 있으면 ─────────────────┘
                                             (한도 초과·결과 불명이면 END)

"체크포인트"는 노드 하나가 끝날 때마다 상태를 저장해 두는 것이다. 서버가 죽어도
마지막 저장 지점부터 이어 할 수 있다. 저장 단위를 구분하는 키가 thread_id(방 단위)다.

── 누가 부르나 ──
app/nodes/team_manager.py의 run_team_manager가 build_team_manager_graph()로 그래프를
만들고 start_run()으로 실행한다(트리거: 정기 점검, 답장, 담당 제안 거절, 회의 정리 후, 고충 처리).
decide에는 LLMClient.choose_tool을 감싼 함수, execute에는 SpringToolClient.call_tool을 넣는다.
"""

import json
from collections.abc import Awaitable, Callable
from typing import Any, Literal, Protocol, TypedDict

from langgraph.graph import END, START, StateGraph
from langgraph.types import Command, interrupt
from pydantic import BaseModel, ValidationError

from app.graphs.thread import belongs_to_room
from app.llm.client import tool_result_item
from app.tools.client import ToolError, ToolResultUnknownError
from app.tools.spec import ToolChoice, ToolSpec

# 한 번 실행의 한도 (PRD "코드가 지키는 규칙", CLAUDE.md 7절)
# AI가 같은 일을 무한히 반복하거나 팀에 메시지를 쏟아내는 것을 코드로 막는다
MAX_TOOL_CALLS = 8
MAX_WRITE_CALLS = 3

# 인자 검증 오류를 모델에게 알릴 때의 상한. 결과는 다음 요청에 계속 실리므로 작게 잡는다
_MAX_ARG_ERRORS = 8
_MAX_FIELD_PATH_LENGTH = 100
_MAX_FIELD_MESSAGE_LENGTH = 200

# Pydantic 오류 종류 → 우리가 쓴 안내 문장. Pydantic의 원래 메시지는 입력 일부를 담을 수 있어 쓰지 않는다
_TIME_MESSAGE = "offset을 포함한 ISO 8601 시각이어야 합니다. 해당 없는 필드면 키 자체를 생략합니다"
_ARG_ERROR_MESSAGES = {
    "missing": "필수 필드가 없습니다",
    "extra_forbidden": "정의되지 않은 필드입니다. 키 자체를 생략합니다",
    "string_pattern_mismatch": (
        "값의 형식이 틀렸습니다. ID는 도구 결과의 숫자 문자열을 그대로 쓰고, 글은 비워 두지 않습니다"
    ),
    "enum": "스키마에 정한 값 중 하나가 아닙니다",
    "datetime_parsing": _TIME_MESSAGE,
    "datetime_from_date_parsing": _TIME_MESSAGE,
    "timezone_aware": _TIME_MESSAGE,
}
_DEFAULT_ARG_MESSAGE = "값의 타입, 길이, 개수가 스키마와 다릅니다. 해당 없는 필드면 키 자체를 생략합니다"

# 실행이 끝난 이유. Literal은 "이 문자열 중 하나만 된다"는 뜻 (Java의 enum과 비슷)
#   COMPLETED             AI가 더 할 일이 없다고 판단
#   TOOL_BUDGET_EXCEEDED  8회/3회 한도 초과
#   TOOL_RESULT_UNKNOWN   쓰기가 반영됐는지 알 수 없어 안전하게 중단
#   INTERRUPTED           제보자 승인을 기다리며 멈춤(재개 API로 이어 간다). 그래프 상태가 아니라
#                         start_run/resume_approval이 "대기 중인 thread"를 보고 붙이는 값이다
StopReason = Literal["COMPLETED", "TOOL_BUDGET_EXCEEDED", "TOOL_RESULT_UNKNOWN", "INTERRUPTED"]

# 노드 이름. 앞의 밑줄(_)은 "이 파일 안에서만 쓴다"는 Python 관례다
_DECIDE = "decide"
_EXECUTE = "execute"
_REQUEST_APPROVAL = "request_approval"
_WAIT_APPROVAL = "wait_approval"

# 승인 뒤 재개할 때 모델의 다음 입력에 붙이는 안내. 모델은 이 안내를 받아야 create_rule_vote를 부른다
APPROVED_NOTICE = "제보자가 승인했고 게시 시각이 되었습니다."


class RunConflictError(ValueError):
    """실행을 시작·재개할 수 없는 상태다(이미 쓴 run_id, 다른 방의 thread 등). API는 409로 알린다.

    사전검사에서만 직접 던진다. 그래프 안에서 난 다른 ValueError와 구분하기 위한 전용 예외다.
    ValueError를 상속해 ValueError를 기대하던 기존 호출자도 그대로 잡힌다.
    """


class TeamManagerState(TypedDict):
    """한 번 실행하는 동안 노드들이 함께 보는 상태. 체크포인트에 그대로 저장된다.

    TypedDict는 "정해진 키만 가진 딕셔너리"다. 객체가 아니라서 state["run_id"]처럼 읽는다.
    """

    # 이번 실행의 ID (Spring의 agent_runs). 멱등키를 만드는 재료다
    run_id: str
    # 팀 방 ID. 도구 호출마다 함께 보낸다
    room_id: str
    # LLM의 다음 요청에 그대로 넣는 항목 (모양은 app/llm/client.py가 정한다)
    # = 이번 실행에서 AI가 말한 것 + 도구 결과의 누적 기록
    input_items: list[dict[str, Any]]
    # 지금까지 시도한 도구 호출 수. step 번호로도 쓴다
    tool_call_count: int
    # 그중 데이터를 바꾸는 호출 수
    write_call_count: int
    # 판단 노드가 고르고 아직 실행 노드가 처리하지 않은 호출 {name, args, call_id}
    # 두 노드 사이에서 "할 일"을 건네주는 칸이다
    pending_call: dict[str, Any] | None
    # None이면 계속, 값이 있으면 종료
    stop_reason: StopReason | None
    # 이 thread에서 시작한 run_id. 같은 run_id로 다시 시작하면 step과 멱등키가 겹친다
    started_run_ids: list[str]
    # 검토를 통과한 제안 {proposalId, version, contentHash}. 없으면 None (고충 실행에서만 쓴다)
    proposal: dict[str, Any] | None
    # 승인 요청(A108)을 보내야 하거나 승인을 기다리는 중이면 True. 갈림길이 읽는다
    approval_pending: bool


class Execute(Protocol):
    """SpringToolClient.call_tool과 같은 시그니처.

    Protocol은 Java의 interface와 비슷하다. 다만 implements를 쓰지 않아도
    모양(인자와 반환)이 같으면 통과한다. 테스트는 같은 모양의 가짜 객체를 넣는다.
    """

    def __call__(
        self,
        name: str,
        payload: dict[str, Any],
        *,  # 이 뒤의 인자는 반드시 이름을 붙여 넘긴다: run_id=..., step=...
        run_id: str,
        room_id: str,
        step: int,
        is_write: bool,
    ) -> Awaitable[Any]: ...


class RequestApproval(Protocol):
    """ComplaintExecute.request_approval(A108)과 같은 시그니처."""

    def __call__(
        self, proposal: dict[str, Any], *, run_id: str, room_id: str
    ) -> Awaitable[Any]: ...


# 판단 함수의 모양: 상태를 받아 AI의 선택(ToolChoice)을 돌려주는 async 함수
# Java로 치면 Function<TeamManagerState, CompletableFuture<ToolChoice>>
Decide = Callable[[TeamManagerState], Awaitable[ToolChoice]]


def build_team_manager_graph(
    *,
    decide: Decide,
    tools: list[ToolSpec],
    execute: Execute,
    checkpointer: Any = None,
    request_approval: "RequestApproval | None" = None,
) -> Any:
    """트리거에 허용된 도구(tools)만 실행하는 그래프를 만든다.

    Args:
        decide: AI에게 다음 도구를 묻는 함수. 밖에서 넣어 주므로(DI) 테스트는 가짜를 쓴다
        tools: 이번 트리거에서 허용할 도구만. 16개를 전부 넘기지 않는다 (ai.md 3절)
        execute: 도구를 실제로 호출하는 함수
        checkpointer: 상태 저장소. 운영은 PostgreSQL, 테스트는 메모리
        request_approval: 고충 실행의 승인 요청(A108). 주면 review_proposal이 passed일 때
            execute → request_approval → wait_approval(interrupt) → decide 순으로 간다.
            노드를 나눈 이유: 재개하면 interrupt를 낸 노드를 처음부터 다시 실행하므로
            A108을 같은 노드에 두면 승인 요청이 한 번 더 나간다. 생략하면 승인 단계가 없다

    Returns:
        실행할 수 있게 조립(compile)된 그래프
    """
    # 이름으로 빠르게 찾기 위한 Map<String, ToolSpec>
    allowed = {tool.name: tool for tool in tools}

    # 아래 함수들은 이 함수 안에 정의돼 있어 decide, allowed, execute를 그대로 쓸 수 있다
    # (Java의 람다가 바깥 지역 변수를 쓰는 것과 같은 "클로저")

    async def decide_node(state: TeamManagerState) -> dict[str, Any]:
        """AI에게 다음에 쓸 도구를 묻고, 그 답을 상태에 적는다. 실행은 하지 않는다.

        돌려준 딕셔너리의 키만 상태에 덮어쓰이고 나머지는 그대로다.
        """
        choice = await decide(state)
        update: dict[str, Any] = {
            # [*a, *b]는 두 리스트를 이어 붙인 새 리스트. 원본은 바꾸지 않는다
            "input_items": [*state["input_items"], *choice.output_items],
        }
        if choice.call is None:
            # AI가 도구를 고르지 않았다 = 할 일이 끝났다
            update["pending_call"] = None
            update["stop_reason"] = "COMPLETED"
        else:
            # 여기서는 적어 두기만 한다. 이 노드가 끝나면 선택이 저장되므로, 도구 실행 중에
            # 서버가 죽어도 resume_run으로 재개하면 AI에게 다시 묻지 않고 같은 도구를 실행한다
            update["pending_call"] = {
                "name": choice.call.name,
                "args": choice.call.args,
                "call_id": choice.call.call_id,
            }
        return update

    async def execute_node(state: TeamManagerState) -> dict[str, Any]:
        """판단 노드가 적어 둔 도구를 검사한 뒤 실행하고, 결과를 기록에 붙인다.

        검사 순서: 한도 → 허용된 도구인가 → 인자 형식이 맞는가 → 실행
        """
        call = state["pending_call"]
        assert call is not None  # decide가 고른 게 있을 때만 여기로 온다
        tool = allowed.get(call["name"])  # 허용 목록에 없으면 None
        tool_count = state["tool_call_count"]
        write_count = state["write_call_count"]

        def finish(output: str, **extra: Any) -> dict[str, Any]:
            """어떤 결과로 끝나든 같은 모양의 상태 변경을 만든다.

            성공이든 거절이든 반드시 그 호출의 결과(이름과 call_id가 같은 항목)를
            붙여야 한다. 빠지면 LLM이 다음 요청을 거절한다.
            **extra는 stop_reason처럼 추가로 덮어쓸 값을 받는다.
            """
            item = tool_result_item(call["name"], call["call_id"], output)
            return {
                "input_items": [*state["input_items"], item],
                "pending_call": None,  # 처리했으므로 비운다
                "proposal": None,  # 성공 분기에서만 다시 채운다
                "approval_pending": False,
                "tool_call_count": tool_count,
                "write_call_count": write_count,
                **extra,
            }

        # 한도를 넘는 호출은 실행하지 않고 루프를 끝낸다
        # (9번째 도구, 또는 4번째 쓰기)
        if tool_count >= MAX_TOOL_CALLS or (
            tool is not None and tool.is_write and write_count >= MAX_WRITE_CALLS
        ):
            return finish(
                _error_output("TOOL_BUDGET_EXCEEDED", "도구 호출 한도를 넘었습니다"),
                stop_reason="TOOL_BUDGET_EXCEEDED",
            )

        # 실행 전에 거절한 호출도 한도에 센다. 카운터는 step이기도 하다
        # (안 세면 AI가 잘못된 호출을 끝없이 반복할 수 있다)
        tool_count += 1
        if tool is None:
            return finish(
                _error_output("TOOL_NOT_ALLOWED", "이 실행에서 쓸 수 없는 도구입니다")
            )
        if tool.is_write:
            write_count += 1

        try:
            # AI가 채운 값을 형식 클래스로 검사·변환한다 (Spring의 @Valid와 비슷)
            args = tool.args_model.model_validate(call["args"])
        except ValidationError as error:
            # 어느 필드를 고쳐야 하는지만 알려 준다. 검증 오류 원문(입력값 포함)은 돌려주지 않는다
            return finish(_error_output(
                "TOOL_ARGS_INVALID",
                "도구 인자가 올바르지 않습니다. fields를 고쳐 다시 호출합니다",
                fields=_argument_errors(error, tool.args_model),
            ))

        try:
            result = await execute(
                tool.name,
                # 객체 → JSON으로 보낼 딕셔너리. by_alias는 필드에 지정한 alias(openapi 이름,
                # 예: memberId)를 키로 쓴다. 자동으로 camelCase로 바꿔 주지는 않는다
                # openapi 도구 입력에는 nullable 필드가 없어 값이 없으면 키를 뺀다
                args.model_dump(mode="json", by_alias=True, exclude_none=True),
                run_id=state["run_id"],
                room_id=state["room_id"],
                step=tool_count,  # run_id + step으로 멱등키가 정해진다
                is_write=tool.is_write,
            )
        except ToolResultUnknownError:
            # 쓰기가 됐는지 모른다. AI가 다시 시도하면 중복될 수 있으므로 여기서 끝낸다
            return finish(
                _error_output("TOOL_RESULT_UNKNOWN", "반영 여부를 알 수 없습니다"),
                stop_reason="TOOL_RESULT_UNKNOWN",
            )
        except ToolError as error:
            # 반영되지 않았다고 볼 수 있는 실패다. 쓰기는 Spring의 거절(예: 하루 1회 초과),
            # 조회는 통신 오류·5xx도 여기로 온다. AI에게 알려 주고 다음 판단을 하게 한다
            output = _error_output(error.code, error.message)
            if error.code == "TOOL_BUDGET_EXCEEDED":
                # Spring도 한도를 따로 센다(이중 방어). 이때는 계속할 이유가 없다
                return finish(output, stop_reason="TOOL_BUDGET_EXCEEDED")
            return finish(output)

        # 검토를 통과한 제안이면 승인 요청 단계로 보낸다(고충 실행에서만)
        extra: dict[str, Any] = {}
        if (
            request_approval is not None
            and tool.name == "review_proposal"
            and isinstance(result, dict)
            and result.get("passed") is True
            and isinstance(result.get("proposal"), dict)
        ):
            extra = {"proposal": result["proposal"], "approval_pending": True}
        # 성공. ensure_ascii=False는 한글을 \uXXXX로 바꾸지 말라는 뜻
        return finish(json.dumps(result, ensure_ascii=False), **extra)

    async def request_approval_node(state: TeamManagerState) -> dict[str, Any]:
        """검토를 통과한 제안을 제보자 승인 대기(A108)에 올린다. 상태 변경만 돌려준다.

        PENDING이 아니거나 거절되면 interrupt 없이 모델 호출도 없이 COMPLETED로 끝낸다.
        대기에 들어가지 못했는데 멈추면 재개할 사람이 없다. 반영 여부를 모르면 중복을 피해 끝낸다.
        """
        assert request_approval is not None and state["proposal"] is not None
        try:
            approval = await request_approval(
                state["proposal"], run_id=state["run_id"], room_id=state["room_id"]
            )
        except ToolResultUnknownError:
            return {"approval_pending": False, "stop_reason": "TOOL_RESULT_UNKNOWN"}
        except ToolError:
            # 승인 대기에 들어가지 못했다. 모델에게 다시 묻지 않고 끝낸다: 모델이 검토 통과(passed)를
            # 승인으로 오해해 승인 없는 게시를 시도하는 길 자체를 없앤다
            return {"approval_pending": False, "stop_reason": "COMPLETED"}
        pending = isinstance(approval, dict) and approval.get("status") == "PENDING"
        if not pending:
            return {"approval_pending": False, "stop_reason": "COMPLETED"}
        return {"approval_pending": True}

    def wait_approval_node(state: TeamManagerState) -> dict[str, Any]:
        """interrupt만 한다. 멈춘 상태는 체크포인트에 저장되고 재개 API가 이어 간다.

        interrupt()는 처음 부르면 그래프를 멈추고, Command(resume=...)로 재개되면 이 노드를
        처음부터 다시 실행하며 interrupt()가 값을 돌려준다. 그래서 부작용은 두지 않는다.
        """
        interrupt("제보자 승인 대기")
        # 재개된 경우만 여기에 온다. 승인 사실은 Spring이 DB 기록으로 확인해 재개를 요청했다
        return {
            "input_items": [
                *state["input_items"],
                {"role": "user", "parts": [{"text": APPROVED_NOTICE}]},
            ],
            "approval_pending": False,
        }

    # 아래 두 함수는 "다음에 어느 노드로 갈지" 정하는 갈림길이다
    def after_decide(state: TeamManagerState) -> str:
        return END if state["stop_reason"] is not None else _EXECUTE

    def after_execute(state: TeamManagerState) -> str:
        if state["stop_reason"] is not None:
            return END
        return _REQUEST_APPROVAL if state.get("approval_pending") else _DECIDE

    def after_request_approval(state: TeamManagerState) -> str:
        if state["stop_reason"] is not None:
            return END
        return _WAIT_APPROVAL if state.get("approval_pending") else END

    # 순서도 조립: 노드를 등록하고 화살표를 잇는다
    builder = StateGraph(TeamManagerState)
    builder.add_node(_DECIDE, decide_node)
    builder.add_node(_EXECUTE, execute_node)
    builder.add_edge(START, _DECIDE)  # 시작하면 무조건 판단부터
    # 세 번째 인자는 갈 수 있는 목적지 목록
    builder.add_conditional_edges(_DECIDE, after_decide, [_EXECUTE, END])
    if request_approval is None:
        builder.add_conditional_edges(_EXECUTE, after_execute, [_DECIDE, END])
    else:
        builder.add_conditional_edges(
            _EXECUTE, after_execute, [_DECIDE, _REQUEST_APPROVAL, END]
        )
        builder.add_node(_REQUEST_APPROVAL, request_approval_node)
        builder.add_node(_WAIT_APPROVAL, wait_approval_node)
        builder.add_conditional_edges(
            _REQUEST_APPROVAL, after_request_approval, [_WAIT_APPROVAL, END]
        )
        builder.add_edge(_WAIT_APPROVAL, _DECIDE)
    return builder.compile(checkpointer=checkpointer)


def _error_output(code: str, message: str, **extra: Any) -> str:
    """도구 오류를 모델에게 돌려줄 요약 문자열로 만든다."""
    return json.dumps({"error": {"code": code, "message": message, **extra}}, ensure_ascii=False)


def _argument_errors(error: ValidationError, args_model: type[BaseModel]) -> list[dict[str, str]]:
    """검증 오류를 {field, message} 목록으로 옮긴다. 모델이 보낸 값과 키 이름은 담지 않는다.

    field는 `options.2.newDueAt` 모양이다. 경로의 키는 스키마에 있는 이름만 쓰고,
    그 밖의 것(모델이 지어낸 키)은 `?`로 바꾼다. 답장 글 같은 것이 키로 올 수 있다.
    """
    known = _property_names(args_model.model_json_schema())
    result: list[dict[str, str]] = []
    # include_input/include_context를 꺼서 입력값이 여기로 들어오지 않게 한다
    details = error.errors(include_url=False, include_input=False, include_context=False)
    for detail in details[:_MAX_ARG_ERRORS]:
        path = ".".join(
            str(part) if isinstance(part, int) or part in known else "?"
            for part in detail["loc"]
        )
        if detail["type"] == "value_error":
            # app/schemas/tools.py에서 우리가 쓴 문장이다. 앞에 붙는 영어 머리말만 뗀다
            message = detail["msg"].removeprefix("Value error, ")
        else:
            message = _ARG_ERROR_MESSAGES.get(detail["type"], _DEFAULT_ARG_MESSAGE)
        result.append({
            "field": (path or "(전체)")[:_MAX_FIELD_PATH_LENGTH],
            "message": message[:_MAX_FIELD_MESSAGE_LENGTH],
        })
    return result


def _property_names(schema: Any) -> set[str]:
    """JSON Schema 안의 모든 properties 키를 모은다($defs의 하위 모델 포함)."""
    names: set[str] = set()
    if isinstance(schema, dict):
        names.update(schema.get("properties", {}))
        children: Any = schema.values()
    elif isinstance(schema, list):
        children = schema
    else:
        return names
    for child in children:
        names |= _property_names(child)
    return names


def _config(thread_id: str) -> dict[str, Any]:
    """LangGraph에게 어느 thread의 체크포인트를 쓸지 알려 주는 설정 모양."""
    return {"configurable": {"thread_id": thread_id}}


async def start_run(
    graph: Any,
    *,
    run_id: str,
    room_id: str,
    thread_id: str,
    input_items: list[dict[str, Any]] | None = None,
) -> dict[str, Any]:
    """새 실행을 시작한다. 카운터는 0에서 시작한다.

    input_items가 주어지면 그것이 모델에게 처음 보여 줄 입력("왜 깨어났는지")이다.
    생략하면 빈 목록으로 시작한다.

    그 thread에서 이미 쓴 run_id는 거절한다. 끊긴 실행은 resume_run으로만 잇는다.

    Returns:
        실행이 끝난 뒤의 상태 (stop_reason으로 왜 끝났는지 확인)

    Raises:
        RunConflictError: run_id가 비었거나, thread가 그 방 것이 아니거나, 이미 쓴 run_id
    """
    if not run_id:
        raise RunConflictError("run_id가 비었습니다")
    # 다른 방의 thread에 이 방의 실행을 섞는 것을 막는다
    if not room_id or not belongs_to_room(thread_id, room_id):
        raise RunConflictError("thread_id가 그 방의 thread가 아닙니다")

    config = _config(thread_id)
    # 이 thread에 저장돼 있는 마지막 상태를 읽는다
    snapshot = await graph.aget_state(config)
    started = list(snapshot.values.get("started_run_ids", []))
    if run_id in started:
        raise RunConflictError("이 thread에서 이미 시작한 run_id입니다")

    # started_run_ids를 뺀 모든 칸을 새 값으로 채우므로 이전 실행의 값이 남지 않는다
    initial: TeamManagerState = {
        "run_id": run_id,
        "room_id": room_id,
        # 첫 입력(트리거 이름, 허용된 context)을 호출한 쪽이 만들어 준다. 없으면 빈 목록
        # list(...)로 복사해 호출한 쪽의 리스트와 상태가 같은 객체를 공유하지 않게 한다
        "input_items": list(input_items) if input_items is not None else [],
        "tool_call_count": 0,
        "write_call_count": 0,
        "pending_call": None,
        "stop_reason": None,
        "started_run_ids": [*started, run_id],
        "proposal": None,
        "approval_pending": False,
    }
    # durability="sync": 다음 노드로 가기 전에 저장을 끝낸다. 조금 느리지만, 끊겨도
    # 실행 중이던 노드만 다시 실행하면 된다
    result = await graph.ainvoke(initial, config, durability="sync")
    return await _mark_interrupted(graph, config, result)


async def _mark_interrupted(graph: Any, config: dict[str, Any], result: dict[str, Any]) -> dict[str, Any]:
    """승인 대기에서 멈췄으면 stop_reason을 INTERRUPTED로 바꿔 돌려준다.

    interrupt 노드는 상태를 바꿀 수 없으므로, 저장된 다음 노드가 wait_approval인지로 판단한다.
    """
    snapshot = await graph.aget_state(config)
    if tuple(snapshot.next) == (_WAIT_APPROVAL,):
        return {**result, "stop_reason": "INTERRUPTED"}
    return result


async def resume_run(graph: Any, *, run_id: str, thread_id: str) -> dict[str, Any]:
    """체크포인트에서 그 실행을 잇는다. 끝난 실행이면 다시 실행하지 않고 값을 돌려준다.

    Raises:
        RunConflictError: 그 thread에 저장된 실행이 run_id와 다를 때
    """
    config = _config(thread_id)
    snapshot = await graph.aget_state(config)
    if not run_id or snapshot.values.get("run_id") != run_id:
        raise RunConflictError("이 thread에 재개할 그 실행이 없습니다")
    # 입력 대신 None을 주면 "새로 시작하지 말고 멈춘 곳부터"라는 뜻이다
    return await graph.ainvoke(None, config, durability="sync")


async def resume_approval(
    graph: Any,
    *,
    run_id: str,
    thread_id: str,
    expected_proposal: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """승인 대기로 멈춘 실행을 이어 간다(제보자 승인은 Spring이 DB로 확인한 뒤 요청한다).

    이어 갈 수 있는 상태는 둘이다.
      1. 다음 노드가 wait_approval: Command(resume=True)로 interrupt를 푼다.
      2. 다음 노드가 decide이고, 승인 대기가 아니며, 승인 안내가 이미 입력에 있음:
         재개 중 모델 호출이 실패해 판단 직전에 멈춘 경우다. 같은 run_id 재개로 판단부터 다시 한다.
         (안내가 없으면 승인된 적이 없는 thread이므로 이어 가지 않는다)

    Args:
        expected_proposal: 주면 {proposalId, version, contentHash}가 체크포인트의 제안과 같아야 한다

    Raises:
        RunConflictError: 저장된 실행이 없거나, run_id가 다르거나, 위 두 상태가 아님
            (이미 끝났거나 재개된 실행 포함), 기대한 제안과 저장된 제안이 다름
    """
    config = _config(thread_id)
    snapshot = await graph.aget_state(config)
    values = snapshot.values
    if not run_id or values.get("run_id") != run_id:
        raise RunConflictError("이 thread에 승인을 기다리는 그 실행이 없습니다")
    next_nodes = tuple(snapshot.next)
    if next_nodes == (_WAIT_APPROVAL,):
        resume_input: Any = Command(resume=True)
    elif (
        next_nodes == (_DECIDE,)
        and not values.get("approval_pending")
        and _has_approved_notice(values.get("input_items", []))
    ):
        resume_input = None  # None은 "새로 시작하지 말고 멈춘 곳부터"
    else:
        raise RunConflictError("이 thread에 승인을 기다리는 그 실행이 없습니다")
    if expected_proposal is not None and values.get("proposal") != expected_proposal:
        raise RunConflictError("승인된 제안이 저장된 제안과 다릅니다")
    result = await graph.ainvoke(resume_input, config, durability="sync")
    return await _mark_interrupted(graph, config, result)


def _has_approved_notice(items: list[dict[str, Any]]) -> bool:
    """입력 기록에 승인 안내(wait_approval이 붙인 사용자 항목)가 있는지."""
    return any(
        item.get("role") == "user" and item.get("parts") == [{"text": APPROVED_NOTICE}]
        for item in items
    )
