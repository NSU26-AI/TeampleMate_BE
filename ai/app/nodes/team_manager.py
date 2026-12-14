"""팀 매니저 실행 함수: Spring의 실행 요청(RunRequest)을 그래프 실행으로 옮긴다.

흐름
    RunRequest → 거절 검사(트리거, PRIVATE) → 첫 입력 만들기 → thread 잠금
        → build_team_manager_graph + start_run → StopReason

LLM과 Spring 클라이언트, 체크포인터는 밖에서 넣어 준다(DI). 테스트는 가짜를 넣는다.
부르는 곳은 다음 작업(FastAPI 실행 라우트)이다.

프라이버시: context 값은 프롬프트로 가는 입력이므로 허용 키만 통과시키고 길이를 제한한다.
값은 로그나 예외 메시지에 남기지 않는다(ai.md 6절).
"""

import json
import re
from typing import Any

from app.graphs.locks import ThreadLocks
from app.graphs.team_manager import StopReason, build_team_manager_graph, start_run
from app.llm.client import LLMClient
from app.prompts import Prompt
from app.schemas.run import RunRequest
from app.tools.client import SpringToolClient
from app.tools.registry import tools_for

# 프롬프트로 들어갈 수 있는 context 키. 이 밖의 키(고충 원문 등)는 조용히 버린다
_ALLOWED_CONTEXT_KEYS: tuple[str, ...] = ("taskId", "replyMessageId", "replyText", "memberId")
# 값 길이 상한(글자 수). 긴 답장이 프롬프트를 채우거나 지시문을 끼워 넣는 것을 줄인다
# 상한은 이스케이프 전 원문 기준이다. json.dumps 뒤에는 개행·따옴표·제어문자 이스케이프로 늘어난다(최대 약 6배, \uXXXX 기준. 의도된 값)
_MAX_CONTEXT_VALUE_LENGTH = 2000
# 실행 응답과 기록에 남기는 프롬프트 버전(prompts/team_manager.v1.md)
TEAM_MANAGER_PROMPT_VERSION = 1
# ID 자리의 키는 Spring과 같은 ID 형식만 통과한다(긴 문장이 ID 자리에 오는 것을 막는다)
_ID_KEYS: tuple[str, ...] = ("taskId", "replyMessageId", "memberId")
_ID_PATTERN = re.compile(r"[1-9][0-9]{0,17}")
# 프로세스 하나가 공유하는 기본 잠금. locks를 생략해도 같은 thread가 직렬로 실행된다
_DEFAULT_LOCKS = ThreadLocks()


class RunConflictError(ValueError):
    """이미 시작한 run_id이거나 thread가 그 방 것이 아니다. Spring에는 409로 알린다.

    ValueError를 상속해 기존에 ValueError를 기대하던 호출자도 그대로 잡힌다.
    """


class UnsupportedRunError(Exception):
    """아직 지원하지 않는 실행(고충 PRIVATE 실행은 다음 이슈 범위). Spring에는 422로 알린다."""


def _filter_context(context: dict[str, str]) -> dict[str, str]:
    """허용 키만 남긴다. ID 키는 ID 형식이 아니면 버리고, replyText는 2000자까지 자른다.

    허용 키 순서를 고정해 입력이 항상 같게 한다.
    """
    result: dict[str, str] = {}
    for key in _ALLOWED_CONTEXT_KEYS:
        if key not in context:
            continue
        value = context[key]
        if key in _ID_KEYS:
            if not _ID_PATTERN.fullmatch(value):
                continue
        else:
            value = value[:_MAX_CONTEXT_VALUE_LENGTH]
        result[key] = value
    return result


def _first_input_items(request: RunRequest) -> list[dict[str, Any]]:
    """모델에게 처음 보여 줄 입력: 트리거, triggerKey, 허용된 context를 줄로 나열한 한국어 문장.

    LLM 입력 항목 모양은 {"role": "user", "parts": [{"text": ...}]} 한 개다.
    """
    lines = [
        f"이번 실행의 트리거: {request.trigger}",
        f"triggerKey: {request.trigger_key}",
    ]
    # replyText는 팀원이 쓴 자유 글이다. 개행으로 "memberId: 5" 같은 줄을 위조하지 못하게
    # json.dumps로 따옴표와 이스케이프(\\n)를 붙여 한 줄 문자열 값으로 넣는다
    for key, value in _filter_context(request.context).items():
        lines.append(f"{key}: {json.dumps(value, ensure_ascii=False)}" if key == "replyText"
                     else f"{key}: {value}")
    return [{"role": "user", "parts": [{"text": "\n".join(lines)}]}]


async def run_team_manager(
    *,
    llm: LLMClient,
    tool_client: SpringToolClient,
    checkpointer: Any,
    request: RunRequest,
    prompt: Prompt,
    locks: ThreadLocks | None = None,
) -> StopReason:
    """팀 매니저를 한 번 실행하고 끝난 이유를 돌려준다.

    Args:
        llm: 도구 선택에 쓰는 LLM 클라이언트
        tool_client: Spring 도구 API 클라이언트
        checkpointer: 상태 저장소(운영 PostgresSaver, 테스트 InMemorySaver)
        request: 검증을 마친 실행 요청
        prompt: load_prompt("team_manager", 1)의 결과. 본문이 모델 지시문(instructions)이다
        locks: 같은 thread를 직렬로 실행하는 잠금. 실제 서버는 프로세스 하나에 하나만
            만들어 모든 요청이 공유해야 한다. 생략하면 모듈 공용 기본 잠금을 쓴다

    Raises:
        UnknownTriggerError: 허용표에 없는 트리거 (LLM·Spring 호출 전에 올린다)
        UnsupportedRunError: PRIVATE 실행 (LLM·Spring 호출 전에 올린다)
        RunConflictError(ValueError): thread가 그 방 것이 아니거나 이미 쓴 run_id
    """
    # 검사 순서: 트리거 → visibility. 둘 다 아무것도 부르기 전에 거절한다
    tools = tools_for(request.trigger)
    if request.visibility != "TEAM":
        raise UnsupportedRunError("고충(PRIVATE) 실행은 아직 지원하지 않습니다")

    async def decide(state: Any) -> Any:
        # 허용된 도구만 모델에 노출한다(ai.md 3절). 지금까지의 대화 기록이 state에 있다
        return await llm.choose_tool(
            instructions=prompt.text, input_items=state["input_items"], tools=tools
        )

    graph = build_team_manager_graph(
        decide=decide, tools=tools, execute=tool_client.call_tool, checkpointer=checkpointer
    )
    # 같은 thread의 실행은 한 번에 하나만 (체크포인트·step·멱등키가 겹치지 않게)
    async with (locks if locks is not None else _DEFAULT_LOCKS).guard(request.thread_id):
        try:
            final_state = await start_run(
                graph,
                run_id=request.run_id,
                room_id=request.room_id,
                thread_id=request.thread_id,
                input_items=_first_input_items(request),
            )
        except ValueError as error:
            # start_run의 ValueError는 run_id 재사용·thread 불일치뿐이다. 메시지는 고정 문장
            raise RunConflictError(str(error)) from None
    stop_reason: StopReason = final_state["stop_reason"]
    return stop_reason
