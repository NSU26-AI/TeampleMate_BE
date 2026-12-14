"""고충 실행의 도구 실행기(app.tools.complaint.ComplaintExecute) 테스트.

Spring은 httpx.MockTransport로 대신한다(test_tool_client.py의 FakeSpring). 네트워크를 쓰지 않는다.

계약(Spring DTO 기준)
- A106 POST /internal/v1/rule-proposals: 정의되지 않은 필드는 거절한다. 응답 {id, version, contentHash, status}
- A107 POST /internal/v1/rule-proposals/{id}/reviews: ProposalKey. 응답 {passed, failureReasons}
- A108 POST /internal/v1/rule-proposals/{id}/approval-requests: ProposalKey. 응답 Approval
- A104 POST /internal/v1/tools/create_rule_vote: ProposalKey

가장 막으려는 것: 검토 없는 게시, 모델이 게시 대상을 고르는 것, 고충 원문이 요청에 섞이는 것.
"""

from typing import Any

import httpx
import pytest

from tests.test_tool_client import FakeSpring, _error, _ok

_BASE_URL = "http://spring.test:8080"
_RUN_ID = "101"
_ROOM_ID = "7"
_DRAFTS = f"{_BASE_URL}/internal/v1/rule-proposals"

_DRAFT_ARGS = {"text": "회의 자료는 전날까지 올린다", "options": ["찬성", "반대"]}
_PROPOSAL = {"proposalId": "41", "version": 2, "contentHash": "hash-41"}
# 실행 문맥. summary는 A106에 실어 보내면 안 되는 값이다
_CONTEXT = {"complaintId": "5", "category": "DELAY", "summary": "요약-표식"}
# 승인 뒤 재개할 때 Spring이 더해 주는 문맥(값은 모두 문자열)
_APPROVED = {**_CONTEXT, "proposalId": "41", "proposalVersion": "2", "contentHash": "hash-41"}


def _draft_ok() -> httpx.Response:
    return httpx.Response(
        201, json={"id": "41", "version": 2, "contentHash": "hash-41", "status": "DRAFT"}
    )


def _review_ok(passed: bool = True, reasons: list[str] | None = None) -> httpx.Response:
    return _ok({"passed": passed, "failureReasons": reasons or []})


async def _run(
    spring: FakeSpring,
    name: str,
    payload: dict[str, Any],
    *,
    context: dict[str, str] | None = None,
    step: int = 1,
    is_write: bool = False,
) -> Any:
    """진짜 SpringToolClient에 FakeSpring을 연결해 ComplaintExecute를 한 번 부른다."""
    from app.tools.client import SpringToolClient
    from app.tools.complaint import ComplaintExecute

    async with httpx.AsyncClient(transport=httpx.MockTransport(spring)) as http:
        client = SpringToolClient(http=http, base_url=_BASE_URL, service_token="test-token")
        execute = ComplaintExecute(client, dict(_CONTEXT if context is None else context))
        return await execute(
            name, payload, run_id=_RUN_ID, room_id=_ROOM_ID, step=step, is_write=is_write
        )


async def _request_approval(spring: FakeSpring, proposal: dict[str, Any]) -> Any:
    from app.tools.client import SpringToolClient
    from app.tools.complaint import ComplaintExecute

    async with httpx.AsyncClient(transport=httpx.MockTransport(spring)) as http:
        client = SpringToolClient(http=http, base_url=_BASE_URL, service_token="test-token")
        execute = ComplaintExecute(client, dict(_CONTEXT))
        return await execute.request_approval(proposal, run_id=_RUN_ID, room_id=_ROOM_ID)


# ---------- review_proposal: 초안 저장 → 독립 검토 ----------

async def test_review_proposal은_초안을_저장한_뒤_검토를_부른다() -> None:
    """A106 다음 A107 순서이고, 본문은 Spring DTO의 필드와 정확히 같다(원문·요약은 없다)."""
    spring = FakeSpring(_draft_ok(), _review_ok())

    result = await _run(spring, "review_proposal", dict(_DRAFT_ARGS))

    assert [str(r.url) for r in spring.requests] == [_DRAFTS, f"{_DRAFTS}/41/reviews"]
    assert spring.bodies[0] == {
        "roomId": _ROOM_ID,
        "runId": _RUN_ID,
        "complaintId": "5",
        "source": "COMPLAINT",
        "text": _DRAFT_ARGS["text"],
        "options": _DRAFT_ARGS["options"],
        "evidenceIds": [],
    }
    assert spring.bodies[1] == {"roomId": _ROOM_ID, "runId": _RUN_ID, **_PROPOSAL}
    assert result == {"passed": True, "failureReasons": [], "proposal": _PROPOSAL}


async def test_reasonSummary는_검토_요청에만_싣는다() -> None:
    """A106(ProposalDraftRequest)은 정의되지 않은 필드를 거절한다. A107은 reasonSummary를 받는다."""
    spring = FakeSpring(_draft_ok(), _review_ok())

    await _run(spring, "review_proposal", {**_DRAFT_ARGS, "reasonSummary": "이유"})

    assert "reasonSummary" not in spring.bodies[0]
    assert spring.bodies[1]["reasonSummary"] == "이유"


async def test_초안_키는_run과_step으로_정하고_재실행해도_같은_키를_보낸다() -> None:
    """초안 키는 {run_id}:{step}:draft다. interrupt 뒤 노드가 다시 돌아도 두 요청의 키가 같다."""
    first = FakeSpring(_draft_ok(), _review_ok())
    again = FakeSpring(_draft_ok(), _review_ok())
    rewrite = FakeSpring(_draft_ok(), _review_ok())

    await _run(first, "review_proposal", dict(_DRAFT_ARGS), step=3)
    await _run(again, "review_proposal", dict(_DRAFT_ARGS), step=3)
    await _run(rewrite, "review_proposal", dict(_DRAFT_ARGS), step=4)

    assert first.keys[0] == f"{_RUN_ID}:3:draft"
    assert first.keys == again.keys
    assert first.keys[1] != first.keys[0]
    assert set(rewrite.keys).isdisjoint(first.keys)


async def test_검토에_실패하면_이유를_그대로_돌려준다() -> None:
    """모델이 이유를 보고 다시 쓸 수 있어야 한다. 실행기가 스스로 통과시키거나 다시 쓰지 않는다."""
    spring = FakeSpring(_draft_ok(), _review_ok(False, ["TARGETING"]))

    result = await _run(spring, "review_proposal", dict(_DRAFT_ARGS))

    assert result == {"passed": False, "failureReasons": ["TARGETING"], "proposal": _PROPOSAL}
    assert len(spring.requests) == 2


@pytest.mark.parametrize(("status", "code"), [
    (409, "INVALID_STATE"), (503, "DEPENDENCY_UNAVAILABLE"), (400, "VALIDATION_ERROR"),
])
async def test_초안이_거절되면_검토를_부르지_않는다(status: int, code: str) -> None:
    """근거 부족(INVALID_STATE), 팀원 이름(VALIDATION_ERROR) 등은 코드 그대로 ToolError다.

    초안 요청은 5xx여도 한 번만 보내고 검토는 부르지 않는다.
    """
    from app.tools.client import ToolError

    spring = FakeSpring(_error(status, code))

    with pytest.raises(ToolError) as caught:
        await _run(spring, "review_proposal", dict(_DRAFT_ARGS))

    assert caught.value.code == code
    assert [str(r.url) for r in spring.requests] == [_DRAFTS]


@pytest.mark.parametrize("failure", [
    _error(503, "DEPENDENCY_UNAVAILABLE"),
    _error(500, "INTERNAL_ERROR"),
    httpx.ReadTimeout,
], ids=["503", "500", "통신_오류"])
async def test_검토_요청이_실패하면_같은_키로_한_번_더_보낸다(
    failure: httpx.Response | type[httpx.TransportError],
) -> None:
    """막는 사고: 초안은 저장됐는데 검토 결과를 못 받아, 다시 낸 초안이 거절되고 고충이 멈추는 것."""
    spring = FakeSpring(_draft_ok(), failure, _review_ok())

    result = await _run(spring, "review_proposal", dict(_DRAFT_ARGS))

    assert result == {"passed": True, "failureReasons": [], "proposal": _PROPOSAL}
    first, second = spring.requests[1:]
    assert first.url == second.url
    assert spring.keys[1] == spring.keys[2]
    assert first.content == second.content


async def test_검토_요청이_두_번_실패하면_ToolError로_알린다() -> None:
    """세 번은 보내지 않고, '결과 불명'이 아니라 ToolError라 실행이 이어진다."""
    from app.tools.client import ToolError

    spring = FakeSpring(
        _draft_ok(),
        _error(503, "DEPENDENCY_UNAVAILABLE"),
        _error(503, "DEPENDENCY_UNAVAILABLE"),
    )

    with pytest.raises(ToolError) as caught:
        await _run(spring, "review_proposal", dict(_DRAFT_ARGS))

    assert caught.value.code == "DEPENDENCY_UNAVAILABLE"
    assert len(spring.requests) == 3


@pytest.mark.parametrize("context", [{}, {"complaintId": ""}], ids=["없음", "빈_값"])
async def test_문맥에_complaintId가_없으면_초안을_보내지_않는다(context: dict[str, str]) -> None:
    """어느 고충인지 모르는 초안은 저장하지 않는다."""
    from app.tools.client import ToolError

    spring = FakeSpring()

    with pytest.raises(ToolError) as caught:
        await _run(spring, "review_proposal", dict(_DRAFT_ARGS), context=context)

    assert (caught.value.status_code, caught.value.code) == (409, "INVALID_STATE")
    assert spring.requests == []


async def test_검토가_거절되면_ToolError다() -> None:
    """A107이 4xx로 거절하면 다시 보내지 않고, 통과 결과를 만들어 내지 않는다."""
    from app.tools.client import ToolError

    spring = FakeSpring(_draft_ok(), _error(429, "TOOL_BUDGET_EXCEEDED"))

    with pytest.raises(ToolError) as caught:
        await _run(spring, "review_proposal", dict(_DRAFT_ARGS))

    assert caught.value.code == "TOOL_BUDGET_EXCEEDED"
    assert len(spring.requests) == 2


async def test_검토_요청은_읽기_제한_시간을_120초_이상으로_늘린다() -> None:
    """Spring은 A107 안에서 AI 검토를 동기로 부른다(Spring 쪽 제한 90초).

    막는 사고: 기본 제한(30초)에 먼저 끊겨, 저장된 검토 결과를 받지 못하는 것.
    """
    spring = FakeSpring(_draft_ok(), _review_ok())

    await _run(spring, "review_proposal", dict(_DRAFT_ARGS))

    assert spring.requests[1].extensions["timeout"]["read"] >= 120


# ---------- create_rule_vote: 게시 대상은 문맥에서 ----------

async def test_create_rule_vote는_문맥의_제안으로_투표를_연다() -> None:
    """proposalId, version(정수), contentHash를 문맥에서 채운다. 키는 도구 공통 규칙(run_id+step)이다."""
    from app.tools.idempotency import make_idempotency_key

    spring = FakeSpring(_ok({"id": "77"}))

    result = await _run(
        spring, "create_rule_vote", {}, context=_APPROVED, step=2, is_write=True
    )

    assert result == {"id": "77"}
    [request] = spring.requests
    assert str(request.url) == f"{_BASE_URL}/internal/v1/tools/create_rule_vote"
    assert spring.bodies == [{"roomId": _ROOM_ID, "runId": _RUN_ID, **_PROPOSAL}]
    assert spring.keys == [make_idempotency_key(_RUN_ID, 2)]


@pytest.mark.parametrize("missing", [None, "proposalId", "proposalVersion", "contentHash"])
async def test_문맥에_승인된_제안이_없으면_투표를_부르지_않는다(missing: str | None) -> None:
    """승인 전(문맥에 제안 없음)이거나 일부만 있으면 409 INVALID_STATE이고 Spring을 부르지 않는다."""
    from app.tools.client import ToolError

    context = _CONTEXT if missing is None else {
        k: v for k, v in _APPROVED.items() if k != missing
    }
    spring = FakeSpring()

    with pytest.raises(ToolError) as caught:
        await _run(spring, "create_rule_vote", {}, context=context, is_write=True)

    assert (caught.value.status_code, caught.value.code) == (409, "INVALID_STATE")
    assert spring.requests == []


# ---------- request_approval (A108) ----------

async def test_request_approval은_A108을_제안_키로_부른다() -> None:
    """키는 {run_id}:approval:{proposalId}:{version}이라 재개 때 다시 불려도 같은 키다."""
    approval = {"id": "3", "proposalVersion": 2, "status": "PENDING"}
    spring = FakeSpring(httpx.Response(201, json=approval))

    result = await _request_approval(spring, dict(_PROPOSAL))

    assert result == approval
    [request] = spring.requests
    assert str(request.url) == f"{_DRAFTS}/41/approval-requests"
    assert spring.keys == [f"{_RUN_ID}:approval:41:2"]
    assert spring.bodies == [{"roomId": _ROOM_ID, "runId": _RUN_ID, **_PROPOSAL}]


async def test_request_approval의_거절은_ToolError다() -> None:
    """검토를 통과하지 않은 제안 등은 승인 대기에 들어가지 못한다."""
    from app.tools.client import ToolError

    spring = FakeSpring(_error(409, "INVALID_STATE"))

    with pytest.raises(ToolError) as caught:
        await _request_approval(spring, dict(_PROPOSAL))

    assert caught.value.code == "INVALID_STATE"


async def test_request_approval은_5xx면_같은_키로_2번_보내고_결과_불명을_알린다() -> None:
    """A108은 쓰기다(is_write=True). 승인 대기에 들어갔는지 모르면 실행을 이어가지 않는다."""
    from app.tools.client import ToolResultUnknownError

    spring = FakeSpring(_error(500, "INTERNAL_ERROR"), _error(500, "INTERNAL_ERROR"))

    with pytest.raises(ToolResultUnknownError):
        await _request_approval(spring, dict(_PROPOSAL))

    assert spring.keys == [f"{_RUN_ID}:approval:41:2"] * 2


# ---------- 그 밖의 도구는 그대로 위임 ----------

@pytest.mark.parametrize(("name", "payload", "is_write"), [
    ("list_risky_tasks", {}, False),
    ("get_member_workload", {}, False),
    ("send_private_message", {"text": "기록으로는 확인되지 않았습니다"}, True),
])
async def test_그_밖의_도구는_call_tool에_맡긴다(
    name: str, payload: dict[str, Any], is_write: bool
) -> None:
    """도구 API 경로와 공통 멱등키를 쓴다. 문맥의 complaintId나 수신자를 덧붙이지 않는다."""
    from app.tools.idempotency import make_idempotency_key

    spring = FakeSpring(_ok())

    await _run(spring, name, dict(payload), context=_APPROVED, step=4, is_write=is_write)

    [request] = spring.requests
    assert str(request.url) == f"{_BASE_URL}/internal/v1/tools/{name}"
    assert spring.keys == [make_idempotency_key(_RUN_ID, 4)]
    assert spring.bodies == [{**payload, "roomId": _ROOM_ID, "runId": _RUN_ID}]
