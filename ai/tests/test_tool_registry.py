"""도구 등록부(app.tools.registry)와 도구 인자 모델(app.schemas.tools)의 테스트.

막으려는 것:
- 트리거마다 허용 도구가 달라야 한다(HOURLY에서 답장 분류 도구가 보이면 안 된다).
- 등록 안 된 A 소유 도구는 어디에도, 등록만 된 A 소유 도구는 어떤 트리거에도, 고충 도구는 COMPLAINT_BATCH 밖의 트리거에 새어 들어가면 안 된다.
- 인자 모델이 Spring 요청 DTO와 어긋나면 안 된다(Spring은 정의되지 않은 필드를 거절한다).
- runId·roomId는 SpringToolClient가 채우므로 모델이 만들게 하면 안 된다.
"""

import re
from datetime import datetime

import pytest
from pydantic import ValidationError

import app.schemas.tools  # noqa: F401  (모듈이 있어야 하며, 없으면 ImportError로 Red가 된다)
from app.tools.registry import TOOLS, TRIGGER_TOOLS, UnknownTriggerError, tools_for

# Spring @AgentTool(write=...)의 정답표
EXPECTED_WRITE = {
    "list_risky_tasks": False,
    "get_task_detail": False,
    "get_member_workload": False,
    "rank_assignees": False,
    "send_message": True,
    "save_reply_class": True,
    "propose_assignee": True,
    "create_reassign_vote": True,
    "review_proposal": False,
    "send_private_message": True,
    "create_rule_vote": True,
    # 회의 도구 2개(#91): 등록만 됐고 어떤 트리거에도 아직 허용되지 않는다(트리거 결정은 #66)
    "get_attendance_stats": False,
    "search_memory": False,
    # 방 상태·회의 제안(#113): 등록만 됐고 어떤 트리거에도 허용되지 않는다
    "get_room_status": False,
    "propose_meeting": True,
}

EXPECTED_TRIGGER_TOOLS = {
    "HOURLY": {"list_risky_tasks", "get_task_detail", "send_message"},
    "REPLY": {
        "get_task_detail", "get_member_workload", "rank_assignees",
        "save_reply_class", "send_message", "create_reassign_vote",
    },
    "ASSIGNMENT_REJECTED": {
        "get_task_detail", "rank_assignees", "get_member_workload", "propose_assignee",
    },
    # 회의록 확정 뒤 담당 제안(PRD 트리거 "회의 정리 후", #85)
    "MINUTES_READY": {
        "get_task_detail", "rank_assignees", "get_member_workload", "propose_assignee",
    },
    "COMPLAINT_BATCH": {
        "list_risky_tasks", "get_member_workload", "review_proposal",
        "send_private_message", "create_rule_vote",
    },
}

# 등록부에 아직 없는 A 소유 도구(Spring 쪽 테이블이 없어 범위 밖)
A_OWNED = {"find_meeting_slots", "get_rubric_readiness"}
# 등록은 됐지만 어떤 트리거에도 허용하지 않은 방 상태·회의 제안 도구(#113)
ROOM_MEETING_TOOLS = {"get_room_status", "propose_meeting"}
# 등록은 됐지만 어떤 트리거에도 허용하지 않은 회의 도구
MEETING_TOOLS = {"get_attendance_stats", "search_memory"}
COMPLAINT_TOOLS = {"create_rule_vote", "send_private_message", "review_proposal"}


def _names(trigger: str) -> list[str]:
    return [t.name for t in tools_for(trigger)]


def _args(name: str, **values):
    """도구 이름으로 인자 모델을 찾아 alias(camelCase) 값으로 검증한다."""
    return TOOLS[name].args_model.model_validate(values)


# ---------- 허용 목록 ----------

def test_HOURLY에서_save_reply_class는_보이지_않는다():
    """HOURLY 트리거에는 답장 분류 도구가 노출되지 않는다."""
    assert "save_reply_class" not in _names("HOURLY")


def test_REPLY에는_save_reply_class가_있다():
    """REPLY 트리거에는 답장 분류 도구가 있다."""
    assert "save_reply_class" in _names("REPLY")


@pytest.mark.parametrize("trigger", sorted(EXPECTED_TRIGGER_TOOLS))
def test_트리거별_허용표가_정확하다(trigger):
    """트리거별 허용 도구 집합이 브리프의 표와 정확히 같고, 중복이 없다."""
    names = _names(trigger)
    assert len(names) == len(set(names))
    assert set(names) == EXPECTED_TRIGGER_TOOLS[trigger]
    assert set(TRIGGER_TOOLS[trigger]) == EXPECTED_TRIGGER_TOOLS[trigger]


def test_ASSIGNMENT_REJECTED는_쓰기_도구가_propose_assignee뿐이다():
    """담당 거절 트리거에서는 메시지·투표 같은 쓰기 도구가 보이지 않는다."""
    writes = {t.name for t in tools_for("ASSIGNMENT_REJECTED") if t.is_write}
    assert writes == {"propose_assignee"}


def test_MINUTES_READY는_정한_순서의_4개다():
    """회의 정리 후에는 담당 제안에 필요한 도구 4개만 정한 순서로 노출한다(#85, ai.md 3절).

    막는 사고: 회의록 확정 직후의 실행이 팀 메시지를 보내거나 투표를 만드는 것.
    """
    assert TRIGGER_TOOLS["MINUTES_READY"] == (
        "get_task_detail", "rank_assignees", "get_member_workload", "propose_assignee",
    )


def test_MINUTES_READY는_쓰기_도구가_propose_assignee뿐이다():
    """회의 정리 후의 쓰기는 담당 제안 하나뿐이다. 메시지·투표는 보이지 않는다."""
    writes = {t.name for t in tools_for("MINUTES_READY") if t.is_write}
    assert writes == {"propose_assignee"}


def test_모든_허용_도구_이름이_TOOLS에_있다():
    """허용표가 등록되지 않은 이름을 가리키면 안 된다."""
    for trigger, names in TRIGGER_TOOLS.items():
        for name in names:
            assert name in TOOLS, f"{trigger}: {name}"


def test_TOOLS는_정확히_15개다():
    """등록된 도구는 15개(고충 3개, 회의 2개, 방 상태·회의 제안 2개 포함)이고 이름 키와 spec.name이 같다."""
    assert set(TOOLS) == set(EXPECTED_WRITE)
    for key, spec in TOOLS.items():
        assert spec.name == key


@pytest.mark.parametrize("trigger", sorted(set(EXPECTED_TRIGGER_TOOLS) - {"COMPLAINT_BATCH"}))
def test_다른_트리거에는_A_소유_도구와_고충_도구가_없다(trigger):
    """등록 안 된 A 소유 도구와 고충 도구는 COMPLAINT_BATCH 밖에서는 노출되지 않는다.

    특히 고충 접수 직후의 실행에서 create_rule_vote를 부를 수 없어야 한다(CLAUDE.md 7절).
    """
    names = set(_names(trigger))
    assert not (names & A_OWNED)
    assert not (names & ROOM_MEETING_TOOLS)
    assert not (names & COMPLAINT_TOOLS)


def test_TOOLS와_TRIGGER_TOOLS_어디에도_등록_안_된_A_소유_도구가_없다():
    """find_meeting_slots, get_rubric_readiness는 등록부 자체에도 들어 있지 않다."""
    assert not (set(TOOLS) & A_OWNED)
    used = {n for names in TRIGGER_TOOLS.values() for n in names}
    assert not (used & A_OWNED)


def test_COMPLAINT_BATCH는_정한_순서의_5개다():
    """허용표의 순서(모델에 노출하는 순서)까지 고정한다. 팀 메시지·재배분 도구는 없다."""
    assert TRIGGER_TOOLS["COMPLAINT_BATCH"] == (
        "list_risky_tasks", "get_member_workload", "review_proposal",
        "send_private_message", "create_rule_vote",
    )


def test_COMPLAINT_BATCH의_쓰기_도구는_2개뿐이다():
    """쓰기는 1:1 답장과 규칙 투표뿐이다. 검토 요청은 쓰기 3회에 들지 않는다."""
    writes = {t.name for t in tools_for("COMPLAINT_BATCH") if t.is_write}
    assert writes == {"send_private_message", "create_rule_vote"}


@pytest.mark.parametrize(
    "trigger",
    ["VOTE_CLOSED", "PRE_SUBMISSION", "NOPE", "", "hourly"],
)
def test_모르는_트리거는_UnknownTriggerError(trigger):
    """아직 지원하지 않거나 존재하지 않는 트리거는 조용히 빈 목록을 주지 않고 예외를 낸다."""
    with pytest.raises(UnknownTriggerError):
        tools_for(trigger)


# ---------- 쓰기 여부 ----------

@pytest.mark.parametrize("name,is_write", sorted(EXPECTED_WRITE.items()))
def test_쓰기_여부가_Spring_AgentTool_write와_같다(name, is_write):
    """is_write는 호출 한도(쓰기 3회)를 세는 기준이라 Spring과 어긋나면 안 된다."""
    assert TOOLS[name].is_write is is_write


def test_모든_도구_설명은_비어_있지_않은_한국어_문장이다():
    """description은 모델이 도구를 고르는 근거다. 비어 있거나 한글이 없으면 안 된다."""
    for name, spec in TOOLS.items():
        assert spec.description.strip(), name
        assert re.search(r"[가-힣]", spec.description), name


# ---------- 인자 모델 공통 ----------

def _all_keys(node):
    """JSON 스키마 전체에서 properties 키 이름을 모은다(중첩 포함)."""
    keys = set()
    if isinstance(node, dict):
        props = node.get("properties")
        if isinstance(props, dict):
            keys |= set(props)
        for v in node.values():
            keys |= _all_keys(v)
    elif isinstance(node, list):
        for v in node:
            keys |= _all_keys(v)
    return keys


@pytest.mark.parametrize("name", sorted(EXPECTED_WRITE))
def test_인자_모델의_JSON_스키마에_runId_roomId가_없다(name):
    """runId·roomId는 SpringToolClient가 채운다. 모델이 지어내면 안 된다."""
    schema = TOOLS[name].args_model.model_json_schema(by_alias=True)
    keys = _all_keys(schema)
    assert "runId" not in keys
    assert "roomId" not in keys
    assert "run_id" not in keys
    assert "room_id" not in keys


@pytest.mark.parametrize("name", sorted(EXPECTED_WRITE))
def test_모든_도구는_reasonSummary를_선택_인자로_갖는다(name):
    """reasonSummary는 모든 도구의 선택 인자이고 생략해도 통과한다(다른 필수 인자는 채운 상태)."""
    schema = TOOLS[name].args_model.model_json_schema(by_alias=True)
    assert "reasonSummary" in schema["properties"]
    assert "reasonSummary" not in schema.get("required", [])


_DUE = "2026-12-17T18:00:00+09:00"

# 도구별로 reasonSummary 말고 필요한 최소 유효 인자
_MINIMAL = {
    "list_risky_tasks": {},
    "get_task_detail": {"taskId": "1"},
    "get_member_workload": {},
    "rank_assignees": {"taskId": "1"},
    "send_message": {"kind": "SUMMARY", "text": "요약입니다"},
    "save_reply_class": {"replyMessageId": "5", "classification": "DONE"},
    "propose_assignee": {"taskId": "1", "memberId": "2", "reason": "시간이 남습니다"},
    "create_reassign_vote": {
        "taskId": "1",
        "closesAt": "2026-12-15T18:00:00+09:00",
        "options": [
            {"label": "연장", "action": "POSTPONE",
             "newDueAt": "2026-12-17T18:00:00+09:00"},
            {"label": "담당 변경", "action": "HANDOVER", "targetMemberId": "3"},
            {"label": "범위 축소", "action": "REDUCE_SCOPE",
             "remainingStepIds": ["1"], "newStepTexts": ["정리"]},
        ],
    },
    "review_proposal": {"text": "회의 자료는 전날까지 올린다", "options": ["찬성", "반대"]},
    "send_private_message": {"text": "기록으로는 확인되지 않았습니다"},
    "create_rule_vote": {},
    "get_room_status": {},
    "propose_meeting": {"reason": "진행이 늦어 회의가 필요합니다", "agendaItems": ["역할 점검"]},
}


@pytest.mark.parametrize("name", sorted(_MINIMAL))
def test_최소_유효_인자는_통과한다(name):
    """정상 경로: 필수 인자만으로 검증이 통과한다."""
    _args(name, **_MINIMAL[name])


@pytest.mark.parametrize("name", sorted(_MINIMAL))
def test_reasonSummary는_500자까지만_허용한다(name):
    """Spring @Size(max=500)과 같다. 500자는 통과, 501자는 거절."""
    _args(name, **_MINIMAL[name], reasonSummary="가" * 500)
    with pytest.raises(ValidationError):
        _args(name, **_MINIMAL[name], reasonSummary="가" * 501)


@pytest.mark.parametrize("name", sorted(_MINIMAL))
def test_알_수_없는_필드는_거절한다(name):
    """Spring이 미정의 필드를 거절하므로 AI 쪽도 extra=forbid로 먼저 막는다."""
    with pytest.raises(ValidationError):
        _args(name, **_MINIMAL[name], unknownField="x")


@pytest.mark.parametrize("name", sorted(_MINIMAL))
def test_runId_roomId를_인자로_주면_거절한다(name):
    """모델이 runId·roomId를 넣어도 받지 않는다(extra=forbid)."""
    with pytest.raises(ValidationError):
        _args(name, **_MINIMAL[name], runId="1")
    with pytest.raises(ValidationError):
        _args(name, **_MINIMAL[name], roomId="1")


# ---------- ID 형식 ----------

@pytest.mark.parametrize("bad", ["0", "01", "abc", "", "-1", "1" * 19, 42, None])
def test_ID는_문자열_양의_정수_18자리_이하만_통과한다(bad):
    """Spring [1-9][0-9]{0,17}과 같다. 숫자형, 0 시작, 19자리는 거절."""
    with pytest.raises(ValidationError):
        _args("get_task_detail", taskId=bad)


@pytest.mark.parametrize("good", ["1", "9", "123456789012345678"])
def test_ID_정상값은_통과한다(good):
    """정상 경로: 1자리~18자리."""
    _args("get_task_detail", taskId=good)


def test_ID_필드는_모든_도구에서_같은_규칙을_쓴다():
    """memberId, replyMessageId, connectedMemberId, 재배분 투표의 taskId도 형식 검사를 받는다."""
    with pytest.raises(ValidationError):
        _args("propose_assignee", taskId="1", memberId="0", reason="이유")
    with pytest.raises(ValidationError):
        _args("save_reply_class", replyMessageId="01", classification="DONE")
    with pytest.raises(ValidationError):
        _args("save_reply_class", replyMessageId="5", classification="BLOCKED",
              connectedMemberId="abc")
    bad_vote = {**_MINIMAL["create_reassign_vote"], "taskId": "0"}
    with pytest.raises(ValidationError):
        _args("create_reassign_vote", **bad_vote)


# ---------- send_message ----------

def test_send_message_FOLLOWUP에_memberId가_없으면_인자_검증_실패():
    """팔로업은 누구에게 무슨 일로 묻는지(memberId, taskId)가 필수다."""
    with pytest.raises(ValidationError):
        _args("send_message", kind="FOLLOWUP", text="진행 어때요?", taskId="1")


def test_send_message_FOLLOWUP에_taskId가_없으면_인자_검증_실패():
    """memberId만 있고 taskId가 없어도 실패한다."""
    with pytest.raises(ValidationError):
        _args("send_message", kind="FOLLOWUP", text="진행 어때요?", memberId="2")


def test_send_message_FOLLOWUP은_memberId_taskId가_있으면_통과한다():
    """정상 경로."""
    _args("send_message", kind="FOLLOWUP", text="진행 어때요?", memberId="2", taskId="1")


def test_send_message_SUMMARY에_memberId가_있으면_거절한다():
    """팀 전체 요약에 특정인을 붙이면 안 된다."""
    with pytest.raises(ValidationError):
        _args("send_message", kind="SUMMARY", text="요약", memberId="2")


def test_send_message_SUMMARY에_taskId가_있으면_거절한다():
    """SUMMARY는 memberId·taskId가 모두 없어야 한다."""
    with pytest.raises(ValidationError):
        _args("send_message", kind="SUMMARY", text="요약", taskId="1")


def test_send_message_SUMMARY는_둘_다_없으면_통과한다():
    """정상 경로."""
    _args("send_message", kind="SUMMARY", text="요약")


@pytest.mark.parametrize("text", ["", "   ", "\n"])
def test_send_message_text가_공백이면_거절한다(text):
    """Spring @NotBlank와 같다."""
    with pytest.raises(ValidationError):
        _args("send_message", kind="SUMMARY", text=text)


def test_send_message_kind는_FOLLOWUP_SUMMARY만_허용한다():
    """정의되지 않은 kind는 거절."""
    with pytest.raises(ValidationError):
        _args("send_message", kind="BROADCAST", text="x")


# ---------- save_reply_class ----------

@pytest.mark.parametrize("cls", ["DONE", "PROGRESS", "BLOCKED", "CANNOT"])
def test_save_reply_class는_네_가지_분류를_받는다(cls):
    """정상 경로."""
    _args("save_reply_class", replyMessageId="5", classification=cls)


def test_save_reply_class_정의되지_않은_분류는_거절한다():
    """DONE|PROGRESS|BLOCKED|CANNOT 외에는 거절."""
    with pytest.raises(ValidationError):
        _args("save_reply_class", replyMessageId="5", classification="UNKNOWN")


def test_save_reply_class_connectedMemberId는_BLOCKED일_때만_통과한다():
    """BLOCKED에서는 통과, 다른 분류에서는 거절."""
    _args("save_reply_class", replyMessageId="5", classification="BLOCKED",
          connectedMemberId="2")
    for cls in ("DONE", "PROGRESS", "CANNOT"):
        with pytest.raises(ValidationError):
            _args("save_reply_class", replyMessageId="5", classification=cls,
                  connectedMemberId="2")


# ---------- propose_assignee ----------

def test_propose_assignee_reason은_필수이고_비면_거절한다():
    """reason은 AI가 쓰는 이유 문장이다(PRD F-10). 없거나 빈 문자열이면 거절."""
    with pytest.raises(ValidationError):
        _args("propose_assignee", taskId="1", memberId="2")
    with pytest.raises(ValidationError):
        _args("propose_assignee", taskId="1", memberId="2", reason="")


# ---------- create_reassign_vote 직렬화 ----------

def test_create_reassign_vote는_Spring_요청_모양으로_직렬화된다():
    """by_alias + exclude_none 직렬화가 Spring ReassignVoteRequest의 JSON 모양과 같다."""
    model = _args(
        "create_reassign_vote",
        taskId="7",
        closesAt="2026-12-15T18:00:00+09:00",
        options=[
            {
                "label": "마감 연장",
                "action": "POSTPONE",
                "newDueAt": "2026-12-17T18:00:00+09:00",
            },
            {"label": "담당 변경", "action": "HANDOVER", "targetMemberId": "3"},
            {
                "label": "범위 축소",
                "action": "REDUCE_SCOPE",
                "remainingStepIds": ["11", "12"],
                "newStepTexts": ["남은 부분 정리"],
            },
        ],
        reasonSummary="마감이 임박했습니다",
    )
    out = model.model_dump(mode="json", by_alias=True, exclude_none=True)

    assert set(out) == {"vote", "reasonSummary"}
    assert out["reasonSummary"] == "마감이 임박했습니다"
    vote = out["vote"]
    assert set(vote) == {"taskId", "closesAt", "options"}
    assert vote["taskId"] == "7"
    assert datetime.fromisoformat(vote["closesAt"]) == datetime.fromisoformat(
        "2026-12-15T18:00:00+09:00"
    )
    first, second, third = vote["options"]
    # 값이 없는 선택 필드는 키 자체가 없어야 한다(Spring이 null을 다르게 볼 수 있다)
    assert set(first) == {"label", "action", "newDueAt"}
    assert datetime.fromisoformat(first["newDueAt"]) == datetime.fromisoformat(
        "2026-12-17T18:00:00+09:00"
    )
    assert second == {"label": "담당 변경", "action": "HANDOVER", "targetMemberId": "3"}
    assert third == {
        "label": "범위 축소",
        "action": "REDUCE_SCOPE",
        "remainingStepIds": ["11", "12"],
        "newStepTexts": ["남은 부분 정리"],
    }


def test_create_reassign_vote_알_수_없는_필드는_선택지_안에서도_거절한다():
    """인자 최상위와 option에 extra=forbid가 적용된다(Spring record도 거절)."""
    vote = _MINIMAL["create_reassign_vote"]
    with pytest.raises(ValidationError):
        _args("create_reassign_vote", **{**vote, "extra": 1})
    # 옵션 하나만 바꾸고 나머지 두 종류는 유효하게 채워(_vote), 거절 이유가 bogus뿐이게 한다
    good_option = {"label": "a", "action": "POSTPONE", "newDueAt": _DUE}
    _args("create_reassign_vote", **_vote(good_option))  # 대조군: bogus가 없으면 통과
    with pytest.raises(ValidationError):
        _args("create_reassign_vote", **_vote({**good_option, "bogus": 1}))


def test_create_reassign_vote_필수_필드_누락은_거절한다():
    """taskId, closesAt, options, label, action은 필수다."""
    with pytest.raises(ValidationError):
        _args("create_reassign_vote")
    base = _MINIMAL["create_reassign_vote"]
    for missing in ("taskId", "closesAt", "options"):
        vote = {k: v for k, v in base.items() if k != missing}
        with pytest.raises(ValidationError):
            _args("create_reassign_vote", **vote)
    # label 누락, action 누락, 공백 label. 나머지 두 종류는 _vote가 유효하게 채우므로
    # 거절 이유는 오직 그 옵션의 필드 때문이다
    for bad_option in ({"action": "POSTPONE", "newDueAt": _DUE}, {"label": "a"},
                       {"label": " ", "action": "POSTPONE", "newDueAt": _DUE}):
        with pytest.raises(ValidationError):
            _args("create_reassign_vote", **_vote(bad_option))
    # 대조군: 같은 모양에서 문제 필드를 고치면 통과한다
    _args("create_reassign_vote",
          **_vote({"label": "a", "action": "POSTPONE", "newDueAt": _DUE}))


_FILLERS = {
    "POSTPONE": {"label": "연장", "action": "POSTPONE", "newDueAt": _DUE},
    "HANDOVER": {"label": "변경", "action": "HANDOVER", "targetMemberId": "3"},
    "REDUCE_SCOPE": {"label": "축소", "action": "REDUCE_SCOPE",
                     "remainingStepIds": ["1"], "newStepTexts": ["정리"]},
}


def _vote(*options):
    """options가 1개면 나머지 종류를 유효한 선택지로 채워 3개로 만든다(검사 대상 하나만 두기 위함)."""
    base = _MINIMAL["create_reassign_vote"]
    if len(options) == 1:
        used = options[0].get("action")
        options = (*options, *[f for a, f in _FILLERS.items() if a != used][:2])
    return {**base, "options": list(options)}


def _opt(action, **fields):
    return {"label": "선택지", "action": action, **fields}


def test_create_reassign_vote_option의_ID와_단계_문구_형식을_검사한다():
    """targetMemberId, remainingStepIds는 ID 형식, newStepTexts는 1~500자다."""
    with pytest.raises(ValidationError):
        _args("create_reassign_vote", **_vote(_opt("HANDOVER", targetMemberId="0")))
    ok_scope = {"remainingStepIds": ["1"], "newStepTexts": ["정리"]}
    with pytest.raises(ValidationError):
        _args("create_reassign_vote",
              **_vote(_opt("REDUCE_SCOPE", **{**ok_scope, "remainingStepIds": ["1", "x"]})))
    with pytest.raises(ValidationError):
        _args("create_reassign_vote",
              **_vote(_opt("REDUCE_SCOPE", **{**ok_scope, "newStepTexts": [""]})))
    with pytest.raises(ValidationError):
        _args("create_reassign_vote",
              **_vote(_opt("REDUCE_SCOPE", **{**ok_scope, "newStepTexts": ["가" * 501]})))
    _args("create_reassign_vote",
          **_vote(_opt("REDUCE_SCOPE", **{**ok_scope, "newStepTexts": ["가" * 500]})))


# ---------- option 단위 action 조합 규칙 (openapi VoteOptionInput) ----------

@pytest.mark.parametrize("action", ["ADOPT_RULE", "EXTEND", "X", "", "postpone"])
def test_재배분_투표는_POSTPONE_HANDOVER_REDUCE_SCOPE만_허용한다(action):
    """ADOPT_RULE은 규칙 투표용이라 재배분 도구에서 거절한다. 임의 문자열도 거절."""
    with pytest.raises(ValidationError):
        _args("create_reassign_vote", **_vote(_opt(action, newDueAt=_DUE)))


def test_action별_필수_필드가_있으면_통과한다():
    """정상 경로: POSTPONE=newDueAt, HANDOVER=targetMemberId, REDUCE_SCOPE=두 목록."""
    _args("create_reassign_vote", **_vote(
        _opt("POSTPONE", newDueAt=_DUE),
        _opt("HANDOVER", targetMemberId="3"),
        _opt("REDUCE_SCOPE", remainingStepIds=["1"], newStepTexts=["정리"]),
    ))


@pytest.mark.parametrize(
    "option",
    [
        _opt("POSTPONE"),
        _opt("HANDOVER"),
        _opt("REDUCE_SCOPE"),
        _opt("REDUCE_SCOPE", remainingStepIds=["1"]),
        _opt("REDUCE_SCOPE", newStepTexts=["정리"]),
    ],
)
def test_action별_필수_필드가_없으면_거절한다(option):
    """필수 필드 누락은 거절한다."""
    with pytest.raises(ValidationError):
        _args("create_reassign_vote", **_vote(option))


@pytest.mark.parametrize(
    "option",
    [
        _opt("POSTPONE", newDueAt=_DUE, targetMemberId="3"),
        _opt("POSTPONE", newDueAt=_DUE, remainingStepIds=["1"], newStepTexts=["정리"]),
        _opt("HANDOVER", targetMemberId="3", newDueAt=_DUE),
        _opt("HANDOVER", targetMemberId="3", newStepTexts=["정리"]),
        _opt("REDUCE_SCOPE", remainingStepIds=["1"], newStepTexts=["정리"], newDueAt=_DUE),
        _opt("REDUCE_SCOPE", remainingStepIds=["1"], newStepTexts=["정리"], targetMemberId="3"),
    ],
)
def test_action과_관계없는_필드는_거절한다(option):
    """관계없는 매개변수는 거절한다."""
    with pytest.raises(ValidationError):
        _args("create_reassign_vote", **_vote(option))


@pytest.mark.parametrize("bad", ["2026-12-17T18:00:00", "2026-12-17", "18:00", "내일"])
def test_offset_없는_시각은_거절한다_closesAt(bad):
    """openapi는 offset 포함 ISO 8601만 허용한다."""
    base = _MINIMAL["create_reassign_vote"]
    with pytest.raises(ValidationError):
        _args("create_reassign_vote", **{**base, "closesAt": bad})


@pytest.mark.parametrize("bad", ["2026-12-17T18:00:00", "2026-12-17", "내일"])
def test_offset_없는_시각은_거절한다_newDueAt(bad):
    """newDueAt도 offset이 없으면 거절한다."""
    with pytest.raises(ValidationError):
        _args("create_reassign_vote", **_vote(_opt("POSTPONE", newDueAt=bad)))


@pytest.mark.parametrize("ok", ["2026-12-17T18:00:00Z", "2026-12-17T18:00:00+09:00"])
def test_offset_있는_시각은_통과한다(ok):
    """정상 경로: Z와 +HH:mm 모두 허용."""
    _args("create_reassign_vote", **_vote(_opt("POSTPONE", newDueAt=ok)))


# ---------- options 구성: 세 종류 각 1개씩 정확히 3개 (Spring ReassignVotePort.Options) ----------

def _raw_vote(options):
    """채우기 없이 options를 그대로 쓴다."""
    return {**_MINIMAL["create_reassign_vote"], "options": options}


@pytest.mark.parametrize(
    "options",
    [
        [],
        [_FILLERS["POSTPONE"]],
        [_FILLERS["POSTPONE"], _FILLERS["HANDOVER"]],
        [*_FILLERS.values(), _FILLERS["POSTPONE"]],
        [_FILLERS["POSTPONE"], _FILLERS["POSTPONE"], _FILLERS["HANDOVER"]],
        [_FILLERS["POSTPONE"], _FILLERS["HANDOVER"], _FILLERS["HANDOVER"]],
        [_FILLERS["HANDOVER"], _FILLERS["REDUCE_SCOPE"], _FILLERS["REDUCE_SCOPE"]],
    ],
    ids=["0개", "1개", "2개", "4개", "POSTPONE중복", "REDUCE_SCOPE누락", "POSTPONE누락"],
)
def test_options는_세_종류_각_1개씩_정확히_3개여야_한다(options):
    """개수가 틀리거나 action이 중복·누락되면 Spring이 400을 낸다. AI에서 먼저 거절한다."""
    with pytest.raises(ValidationError):
        _args("create_reassign_vote", **_raw_vote(options))


def test_options_순서와_관계없이_세_종류가_있으면_통과한다():
    """정상 경로: 순서는 상관없다."""
    _args("create_reassign_vote", **_raw_vote(
        [_FILLERS["REDUCE_SCOPE"], _FILLERS["POSTPONE"], _FILLERS["HANDOVER"]]))


# ---------- 모델에게는 한 겹으로, Spring에는 vote로 감싸서 (#34) ----------

def test_재배분_투표_스키마는_vote_겹_없이_필드가_최상위에_있다():
    """실모델이 vote 겹을 빠뜨려 거절이 반복됐다. 모델에게는 평평한 인자를 보여 준다."""
    schema = TOOLS["create_reassign_vote"].args_model.model_json_schema()

    assert set(schema["properties"]) == {"taskId", "closesAt", "options", "reasonSummary"}
    assert set(schema["required"]) == {"taskId", "closesAt", "options"}
    assert schema["additionalProperties"] is False
    assert "ReassignVote" not in schema["$defs"]


def test_vote로_감싼_인자는_거절한다():
    with pytest.raises(ValidationError):
        _args("create_reassign_vote", vote=_MINIMAL["create_reassign_vote"])


def test_reasonSummary가_없으면_본문에는_vote만_있다():
    model = _args("create_reassign_vote", **_MINIMAL["create_reassign_vote"])

    out = model.model_dump(mode="json", by_alias=True, exclude_none=True)

    assert set(out) == {"vote"}
    assert set(out["vote"]) == {"taskId", "closesAt", "options"}


def test_세_종류_규칙_오류는_options_경로로_알린다():
    with pytest.raises(ValidationError) as caught:
        _args("create_reassign_vote", **_raw_vote(
            [_FILLERS["POSTPONE"], _FILLERS["POSTPONE"], _FILLERS["HANDOVER"]]))

    (error,) = caught.value.errors()
    assert error["loc"] == ("options",)


# ---------- 시각은 문자열만 ----------

@pytest.mark.parametrize("bad", [1797500400, 1797500400.5, True])
def test_정수_시각은_거절한다_closesAt(bad):
    """unix time 정수는 pydantic이 시각으로 바꿔 받으므로 따로 막는다."""
    base = _MINIMAL["create_reassign_vote"]
    with pytest.raises(ValidationError):
        _args("create_reassign_vote", **{**base, "closesAt": bad})


@pytest.mark.parametrize("bad", [1797500400, 1797500400.5, True])
def test_정수_시각은_거절한다_newDueAt(bad):
    """newDueAt도 문자열 ISO 8601만 받는다."""
    with pytest.raises(ValidationError):
        _args("create_reassign_vote", **_vote(_opt("POSTPONE", newDueAt=bad)))


# ---------- 모델에게 전달되는 스키마 안내와 검증 메시지 (#34 실모델 구동) ----------

@pytest.mark.parametrize(("field", "action"), [
    ("newDueAt", "POSTPONE"),
    ("targetMemberId", "HANDOVER"),
    ("remainingStepIds", "REDUCE_SCOPE"),
    ("newStepTexts", "REDUCE_SCOPE"),
])
def test_선택지_필드_설명에_넣을_때와_생략할_때가_있다(field, action):
    """모델은 JSON Schema만 본다. 어느 action의 필드인지, 아니면 키를 빼야 하는지 적혀 있어야 한다."""
    schema = TOOLS["create_reassign_vote"].args_model.model_json_schema()
    text = schema["$defs"]["ReassignVoteOption"]["properties"][field]["description"]

    for keyword in (action, "필수", "키 자체를 생략", '"null"'):
        assert keyword in text


def test_선택지_설명에_REDUCE_SCOPE는_두_필드가_모두_필수라고_적혀_있다():
    schema = TOOLS["create_reassign_vote"].args_model.model_json_schema()
    text = schema["$defs"]["ReassignVoteOption"]["description"]

    assert "remainingStepIds와 newStepTexts를 모두" in text


@pytest.mark.parametrize(("option", "missing", "extra"), [
    (_opt("REDUCE_SCOPE", remainingStepIds=["1"]), "newStepTexts", None),
    (_opt("HANDOVER", newDueAt=_DUE), "targetMemberId", "newDueAt"),
])
def test_조합_오류_메시지는_빠진_필드와_빼야_할_필드를_알려_준다(option, missing, extra):
    """'~만 넣어야 합니다'로는 무엇을 고칠지 알 수 없다."""
    with pytest.raises(ValidationError) as caught:
        _args("create_reassign_vote", **_vote(option))

    (error,) = caught.value.errors()
    assert f"빠진 필드: {missing}" in error["msg"]
    if extra:
        assert f"빼야 할 필드: {extra}" in error["msg"]
    else:
        assert "빼야 할 필드" not in error["msg"]


def test_connectedMemberId_설명은_도움을_요청할_팀원이라고_안내한다():
    """Spring은 이 팀원에게 도움 요청을 보낸다. '막은 사람'으로 안내하면 엉뚱한 사람이 연결된다."""
    schema = TOOLS["save_reply_class"].args_model.model_json_schema()
    field = schema["properties"]["connectedMemberId"]["description"]

    for text in (schema["description"], field):
        assert "도움을 요청할 팀원" in text
        assert "원인" not in text and "막은 팀원" not in text


# ---------- 고충 도구 인자 (#51) ----------

@pytest.mark.parametrize("options", [["가", "나"], ["가", "나", "다"]], ids=["2개", "3개"])
def test_review_proposal_선택지는_2개나_3개다(options):
    """정상 경로: Spring ProposalDraftRequest의 @Size(min=2, max=3)과 같다."""
    _args("review_proposal", text="규칙", options=options)


@pytest.mark.parametrize("values", [
    {"text": "규칙", "options": []},
    {"text": "규칙", "options": ["가"]},
    {"text": "규칙", "options": ["가", "나", "다", "라"]},
    {"text": "규칙", "options": ["가", ""]},
    {"text": "", "options": ["가", "나"]},
    {"options": ["가", "나"]},
    {"text": "규칙"},
], ids=["0개", "1개", "4개", "빈_선택지", "빈_문구", "문구_누락", "선택지_누락"])
def test_review_proposal_잘못된_인자는_거절한다(values):
    """Spring이 400으로 거절할 초안은 AI에서 먼저 막는다."""
    _args("review_proposal", text="규칙", options=["가", "나"])  # 대조군
    with pytest.raises(ValidationError):
        _args("review_proposal", **values)


@pytest.mark.parametrize("values", [{}, {"text": ""}], ids=["누락", "빈_문장"])
def test_send_private_message_text는_필수다(values):
    """빈 답장은 보내지 않는다."""
    _args("send_private_message", text="답")  # 대조군
    with pytest.raises(ValidationError):
        _args("send_private_message", **values)


@pytest.mark.parametrize("name,field", [
    ("review_proposal", "complaintId"),
    ("review_proposal", "source"),
    ("review_proposal", "evidenceIds"),
    ("review_proposal", "passed"),
    ("send_private_message", "memberId"),
    ("send_private_message", "complaintId"),
    ("create_rule_vote", "proposalId"),
    ("create_rule_vote", "version"),
    ("create_rule_vote", "contentHash"),
    ("create_rule_vote", "text"),
])
def test_고충_도구는_대상과_판정을_모델에게_맡기지_않는다(name, field):
    """수신자, 고충, 근거, 판정, 게시할 제안은 실행 문맥과 서버가 정한다. 모델이 넣으면 거절한다."""
    _args(name, **_MINIMAL[name])  # 대조군
    with pytest.raises(ValidationError):
        _args(name, **_MINIMAL[name], **{field: "1"})
    assert field not in TOOLS[name].args_model.model_json_schema(by_alias=True)["properties"]


def test_review_proposal_설명은_정한_문장이다():
    """모델이 재작성 흐름을 알 수 있어야 한다(브리프가 문장을 정했다)."""
    assert TOOLS["review_proposal"].description == (
        "규칙 문구와 선택지 2~3개를 저장하고 독립 검토를 받는다. 실패하면 이유를 반영해 다시 부른다."
    )


# ---------- 회의 도구 2개 (#91) ----------

def test_회의_도구_2개는_등록됐고_조회_전용이다():
    """get_attendance_stats, search_memory는 TOOLS에 있고 쓰기가 아니다(쓰기 한도를 쓰지 않는다)."""
    for name in MEETING_TOOLS:
        assert name in TOOLS
        assert TOOLS[name].is_write is False


def test_회의_도구는_어떤_트리거에도_허용되지_않는다():
    """허용 목록·프롬프트를 바꾸면 ai-eval 재검증이 필요하다. 트리거 결정 전까지 노출하지 않는다."""
    used = {n for names in TRIGGER_TOOLS.values() for n in names}
    assert not (used & MEETING_TOOLS)
    for trigger in TRIGGER_TOOLS:
        assert not (set(_names(trigger)) & MEETING_TOOLS)


def test_기존_트리거의_허용_목록과_순서는_그대로다():
    """회의 도구를 등록해도 기존 5개 트리거의 목록과 순서가 바뀌지 않는다(재현성)."""
    assert TRIGGER_TOOLS == {
        "HOURLY": ("list_risky_tasks", "get_task_detail", "send_message"),
        "REPLY": (
            "get_task_detail", "get_member_workload", "rank_assignees",
            "save_reply_class", "send_message", "create_reassign_vote",
        ),
        "ASSIGNMENT_REJECTED": (
            "get_task_detail", "rank_assignees", "get_member_workload", "propose_assignee",
        ),
        "MINUTES_READY": (
            "get_task_detail", "rank_assignees", "get_member_workload", "propose_assignee",
        ),
        "COMPLAINT_BATCH": (
            "list_risky_tasks", "get_member_workload", "review_proposal",
            "send_private_message", "create_rule_vote",
        ),
    }


def test_GetAttendanceStatsArgs_from_to는_alias로_받고_내보낸다():
    """Python 예약어 from은 from_ 필드와 alias "from"으로 처리하고, 직렬화 키는 from/to다."""
    args = _args("get_attendance_stats",
                 **{"from": "2026-12-01T00:00:00+09:00", "to": "2026-12-15T00:00:00+09:00"})
    dumped = args.model_dump(by_alias=True, exclude_none=True, mode="json")
    assert set(dumped) == {"from", "to"}


@pytest.mark.parametrize("values", [
    {"from": "2026-12-01T00:00:00+09:00"},                                # to 누락
    {"to": "2026-12-15T00:00:00+09:00"},                                  # from 누락
    {"from": "2026-12-01", "to": "2026-12-15"},                           # offset 없는 날짜
    {"from": "2026-12-01T00:00:00", "to": "2026-12-15T00:00:00+09:00"},   # offset 없음
    {"from": 1764547200, "to": "2026-12-15T00:00:00+09:00"},              # 정수 시각
    {"from": "2026-12-01T00:00:00+09:00", "to": "2026-12-15T00:00:00+09:00", "roomId": "1"},
])
def test_GetAttendanceStatsArgs는_잘못된_입력을_거절한다(values):
    with pytest.raises(ValidationError):
        _args("get_attendance_stats", **values)


def test_SearchMemoryArgs_기본값과_범위():
    """query는 1자 이상, limit은 1~10(선택). 값이 없으면 키를 내보내지 않는다."""
    args = _args("search_memory", query="마감 결정")
    assert args.model_dump(by_alias=True, exclude_none=True) == {"query": "마감 결정"}
    assert _args("search_memory", query="a", limit=10).limit == 10
    assert _args("search_memory", query="a", limit=1).limit == 1


@pytest.mark.parametrize("values", [
    {},                                   # query 필수
    {"query": ""},                        # 최소 1자
    {"query": "a", "limit": 0},
    {"query": "a", "limit": 11},
    {"query": "a", "runId": "1"},         # extra 금지
])
def test_SearchMemoryArgs는_잘못된_입력을_거절한다(values):
    with pytest.raises(ValidationError):
        _args("search_memory", **values)


# ---------- 방 상태·회의 제안 도구 2개 (#113) ----------

def test_방_상태_회의_제안_도구는_등록됐고_쓰기_여부가_정해져_있다():
    """get_room_status는 조회, propose_meeting은 쓰기다(Spring @AgentTool write와 같다)."""
    assert TOOLS["get_room_status"].is_write is False
    assert TOOLS["propose_meeting"].is_write is True


def test_방_상태_회의_제안_도구는_어떤_트리거에도_허용되지_않는다():
    """허용 목록·프롬프트 불변(시연 재현성). 트리거에 넣으려면 ai-eval 재검증이 필요하다."""
    used = {n for names in TRIGGER_TOOLS.values() for n in names}
    assert not (used & ROOM_MEETING_TOOLS)
    for trigger in TRIGGER_TOOLS:
        assert not (set(_names(trigger)) & ROOM_MEETING_TOOLS)


def test_범위_밖_A_소유_도구_2개는_등록되지_않았다():
    assert not (set(TOOLS) & A_OWNED)


def test_ProposeMeetingArgs_정상값과_직렬화():
    """agendaItems는 빈 목록·10개·100자까지 통과하고 camelCase 키로 내보낸다."""
    args = _args("propose_meeting", reason="가" * 500, agendaItems=[])
    assert args.model_dump(by_alias=True, exclude_none=True) == {
        "reason": "가" * 500, "agendaItems": []}
    _args("propose_meeting", reason="r", agendaItems=["가" * 100] * 10)


@pytest.mark.parametrize("values", [
    {"reason": "", "agendaItems": []},                      # 빈 이유
    {"reason": "   ", "agendaItems": []},                   # 공백 이유
    {"reason": "가" * 501, "agendaItems": []},              # 이유 501자
    {"reason": "r"},                                        # agendaItems 누락
    {"reason": "r", "agendaItems": ["a"] * 11},             # 안건 11개
    {"reason": "r", "agendaItems": ["가" * 101]},           # 안건 101자
    {"reason": "r", "agendaItems": [" "]},                  # 공백 안건
    {"reason": "r", "agendaItems": [], "extra": "x"},       # 여분 필드
])
def test_ProposeMeetingArgs는_잘못된_입력을_거절한다(values):
    with pytest.raises(ValidationError):
        _args("propose_meeting", **values)
