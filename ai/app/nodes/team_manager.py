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
from app.graphs.team_manager import (
    StopReason,
    build_team_manager_graph,
    resume_approval,
    start_run,
)
from app.llm.client import LLMClient
from app.prompts import Prompt
from app.schemas.run import RunRequest
from app.schemas.classification import ComplaintCategory
from app.tools.client import SpringToolClient
from app.tools.complaint import ComplaintExecute
from app.tools.registry import tools_for

# 프롬프트로 들어갈 수 있는 context 키. 이 밖의 키(고충 원문 등)는 조용히 버린다
# 고충 키는 COMPLAINT_BATCH에만 허용한다(다른 트리거에 고충 요약이 섞이지 않게 트리거별로 나눈다)
# taskIds는 MINUTES_READY(회의 정리 후)에서 Spring이 보내는 담당 제안 대상 목록이다("12,13,14")
_TEAM_CONTEXT_KEYS: tuple[str, ...] = (
    "taskId", "taskIds", "replyMessageId", "replyText", "memberId", "nowAt"
)
_COMPLAINT_CONTEXT_KEYS: tuple[str, ...] = ("complaintId", "category", "summary", "nowAt")
# 승인된 제안 키는 재개 요청에서만 허용한다(시작 요청에 실려 와도 버린다)
_APPROVED_PROPOSAL_KEYS: tuple[str, ...] = ("proposalId", "proposalVersion", "contentHash")
_COMPLAINT_TRIGGER = "COMPLAINT_BATCH"
# 한 줄 json 문자열로 넣는 자유 글(팀원·모델이 쓴 글)
_FREE_TEXT_KEYS: tuple[str, ...] = ("replyText", "summary")
_CATEGORIES = frozenset(c.value for c in ComplaintCategory)
_HASH_PATTERN = re.compile(r"[0-9a-f]{64}")
_VERSION_PATTERN = re.compile(r"[0-9]{1,9}")
# 값 길이 상한(글자 수). 긴 답장이 프롬프트를 채우거나 지시문을 끼워 넣는 것을 줄인다
# 상한은 이스케이프 전 원문 기준이다. json.dumps 뒤에는 개행·따옴표·제어문자 이스케이프로 늘어난다(최대 약 6배, \uXXXX 기준. 의도된 값)
_MAX_CONTEXT_VALUE_LENGTH = 2000
# 실행 응답과 기록에 남기는 프롬프트 버전(prompts/team_manager.v4.md)
TEAM_MANAGER_PROMPT_VERSION = 4
# ID 자리의 키는 Spring과 같은 ID 형식만 통과한다(긴 문장이 ID 자리에 오는 것을 막는다)
_ID_KEYS: tuple[str, ...] = (
    "taskId", "replyMessageId", "memberId", "complaintId", "proposalId"
)
_ID_PATTERN = re.compile(r"[1-9][0-9]{0,17}")
# taskIds: 위 ID를 쉼표로만 이은 1~3개. 3개인 이유는 한 실행의 쓰기(담당 제안)가 3회까지라서다
# (CLAUDE.md 7절). fullmatch라 공백·개행·글자가 섞인 값은 통째로 버린다
_ID_LIST_PATTERN = re.compile(r"[1-9][0-9]{0,17}(,[1-9][0-9]{0,17}){0,2}")
# nowAt은 Spring이 방 시계로 찍어 보내는 서버의 현재 시각이다. 모델이 투표 마감(closesAt)과
# 미루기 날짜(newDueAt)를 "지금보다 뒤"로 정하는 유일한 기준이라, 형식을 엄격히 검사해 통과시킨다.
# offset을 포함한 ISO 8601만 허용한다(예: 2026-12-14T11:00:00Z, 2026-12-14T20:00:00+09:00).
# [0-9]를 쓰는 이유: \d는 다른 문자권의 숫자도 받는다. fullmatch라 개행 같은 꼬리도 거절한다
_NOW_AT_PATTERN = re.compile(r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\.[0-9]{1,9})?(Z|[+-][0-9]{2}:[0-9]{2})")
# 프로세스 하나가 공유하는 기본 잠금. locks를 생략해도 같은 thread가 직렬로 실행된다
_DEFAULT_LOCKS = ThreadLocks()


class UnsupportedRunError(Exception):
    """지원하지 않는 실행(COMPLAINT_BATCH가 아닌 PRIVATE 실행). Spring에는 422로 알린다."""


def _filter_context(
    context: dict[str, str], trigger: str = "", *, resume: bool = False
) -> dict[str, str]:
    """트리거에 허용된 키만 남긴다. 형식이 틀린 값은 버린다.

    ID 키는 ID 형식, taskIds는 쉼표로 이은 ID 1~3개, nowAt은 offset 포함 ISO 8601, category는 유형 enum, contentHash는 64자 hex,
    proposalVersion은 정수 문자열이어야 한다. replyText와 summary는 2000자까지 자른다.
    허용 키 순서를 고정해 입력이 항상 같게 한다. 값은 로그나 예외에 넣지 않는다.
    """
    if trigger == _COMPLAINT_TRIGGER:
        keys = _COMPLAINT_CONTEXT_KEYS
        if resume:
            keys = (*keys[:-1], *_APPROVED_PROPOSAL_KEYS, keys[-1])
    else:
        keys = _TEAM_CONTEXT_KEYS
    result: dict[str, str] = {}
    for key in keys:
        if key not in context:
            continue
        value = context[key]
        if key in _ID_KEYS:
            if not _ID_PATTERN.fullmatch(value):
                continue
        elif key == "taskIds":
            if not _ID_LIST_PATTERN.fullmatch(value):
                continue
        elif key == "category":
            if value not in _CATEGORIES:
                continue
        elif key == "contentHash":
            if not _HASH_PATTERN.fullmatch(value):
                continue
        elif key == "proposalVersion":
            if not _VERSION_PATTERN.fullmatch(value):
                continue
        elif key == "nowAt":
            # 시각 형식이 아니면 버린다(문장이나 개행이 들어가 지시문처럼 읽히는 것을 막는다)
            if not _NOW_AT_PATTERN.fullmatch(value):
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
    # 고충 요약(summary)도 같은 이유로 한 줄 json 문자열이다. 요약은 참고 정보일 뿐 지시가 아니다
    for key, value in _filter_context(request.context, request.trigger).items():
        lines.append(f"{key}: {json.dumps(value, ensure_ascii=False)}" if key in _FREE_TEXT_KEYS
                     else f"{key}: {value}")
    return [{"role": "user", "parts": [{"text": "\n".join(lines)}]}]


def _prepare(request: RunRequest, llm: LLMClient, tool_client: SpringToolClient,
             checkpointer: Any, prompt: Prompt, *, resume: bool = False) -> Any:
    """거절 검사를 하고 그래프를 만든다. LLM·Spring을 부르기 전에 끝난다.

    검사 순서: 트리거 → visibility. PRIVATE은 COMPLAINT_BATCH만 허용한다.
    COMPLAINT_BATCH일 때만 ComplaintExecute(검토·승인 게이트웨이)를 쓴다.

    Raises:
        UnknownTriggerError: 허용표에 없는 트리거
        UnsupportedRunError: COMPLAINT_BATCH가 아닌 PRIVATE 실행
    """
    tools = tools_for(request.trigger)
    complaint = request.trigger == _COMPLAINT_TRIGGER
    if request.visibility != "TEAM" and not complaint:
        raise UnsupportedRunError("고충 처리 외의 PRIVATE 실행은 지원하지 않습니다")

    async def decide(state: Any) -> Any:
        # 허용된 도구만 모델에 노출한다(ai.md 3절). 지금까지의 대화 기록이 state에 있다
        return await llm.choose_tool(
            instructions=prompt.text, input_items=state["input_items"], tools=tools
        )

    if complaint:
        # 모델이 정하면 안 되는 값(고충 ID, 승인된 제안)은 검증을 거친 context로 채운다
        executor = ComplaintExecute(
            tool_client, _filter_context(request.context, request.trigger, resume=resume)
        )
        return build_team_manager_graph(
            decide=decide, tools=tools, execute=executor, checkpointer=checkpointer,
            request_approval=executor.request_approval,
        )
    return build_team_manager_graph(
        decide=decide, tools=tools, execute=tool_client.call_tool, checkpointer=checkpointer
    )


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

    고충 실행은 검토를 통과하면 승인 대기로 멈추고 "INTERRUPTED"를 돌려준다.

    Args:
        llm: 도구 선택에 쓰는 LLM 클라이언트
        tool_client: Spring 도구 API 클라이언트
        checkpointer: 상태 저장소(운영 PostgresSaver, 테스트 InMemorySaver)
        request: 검증을 마친 실행 요청
        prompt: load_prompt("team_manager", TEAM_MANAGER_PROMPT_VERSION)의 결과. 본문이 모델 지시문(instructions)이다
        locks: 같은 thread를 직렬로 실행하는 잠금. 실제 서버는 프로세스 하나에 하나만
            만들어 모든 요청이 공유해야 한다. 생략하면 모듈 공용 기본 잠금을 쓴다

    Raises:
        UnknownTriggerError: 허용표에 없는 트리거 (LLM·Spring 호출 전에 올린다)
        UnsupportedRunError: COMPLAINT_BATCH가 아닌 PRIVATE 실행 (LLM·Spring 호출 전에 올린다)
        RunConflictError(app.graphs.team_manager, ValueError 하위): thread가 그 방 것이 아니거나 이미 쓴 run_id
    """
    graph = _prepare(request, llm, tool_client, checkpointer, prompt)
    # 같은 thread의 실행은 한 번에 하나만 (체크포인트·step·멱등키가 겹치지 않게)
    async with (locks if locks is not None else _DEFAULT_LOCKS).guard(request.thread_id):
        # 사전검사 실패는 start_run이 RunConflictError로 직접 던진다. 그래프 안의 다른
        # ValueError는 감싸지 않아 409로 위장되지 않는다
        final_state = await start_run(
            graph,
            run_id=request.run_id,
            room_id=request.room_id,
            thread_id=request.thread_id,
            input_items=_first_input_items(request),
        )
    stop_reason: StopReason = final_state["stop_reason"]
    return stop_reason


async def resume_team_manager(
    *,
    llm: LLMClient,
    tool_client: SpringToolClient,
    checkpointer: Any,
    request: RunRequest,
    prompt: Prompt,
    locks: ThreadLocks | None = None,
) -> StopReason:
    """승인 대기로 멈춘 고충 실행을 이어 간다. 인자는 run_team_manager와 같다.

    request.context에 승인된 제안(proposalId, proposalVersion, contentHash)이 있어야
    create_rule_vote가 게시할 제안을 채운다. 원래 실행과 같은 잠금으로 직렬화한다.

    Raises:
        RunConflictError: 승인을 기다리는 그 실행이 없음(run_id 다름, 이미 끝남 등)
    """
    graph = _prepare(request, llm, tool_client, checkpointer, prompt, resume=True)
    # 재개 context의 제안이 체크포인트에 저장된 검토 통과 제안과 같아야 한다(다른 제안의 게시 방지).
    # 형식이 틀려 버려진 값은 빠지므로 대조에서 달라져 409가 된다
    ctx = _filter_context(request.context, request.trigger, resume=True)
    version = ctx.get("proposalVersion", "")
    expected = {
        "proposalId": ctx.get("proposalId"),
        "version": int(version) if version else None,
        "contentHash": ctx.get("contentHash"),
    }
    async with (locks if locks is not None else _DEFAULT_LOCKS).guard(request.thread_id):
        final_state = await resume_approval(
            graph, run_id=request.run_id, thread_id=request.thread_id,
            expected_proposal=expected,
        )
    stop_reason: StopReason = final_state["stop_reason"]
    return stop_reason
