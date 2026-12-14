"""팀 매니저가 쓸 수 있는 도구 8개와 트리거별 허용 목록.

흐름: 그래프가 실행을 시작할 때 tools_for(trigger)로 그 트리거에 허용된 ToolSpec만 골라
LLM에 노출한다(ai.md 3절: 16개를 모두 주지 않는다). 허용되지 않은 도구는 모델이 이름을
지어 불러도 그래프가 거절한다.

범위 밖: A 소유 도구 6개(get_room_status 등)와 고충 도구(create_rule_vote 등)는
이 등록부에 넣지 않는다. 쓰기 여부(is_write)는 Spring @AgentTool(write=...)와 같아야 하며
도구 8회·쓰기 3회 한도를 세는 기준이다.
"""

from app.schemas.tools import (
    CreateReassignVoteArgs,
    GetMemberWorkloadArgs,
    GetTaskDetailArgs,
    ListRiskyTasksArgs,
    ProposeAssigneeArgs,
    RankAssigneesArgs,
    SaveReplyClassArgs,
    SendMessageArgs,
)
from app.tools.spec import ToolSpec


class UnknownTriggerError(ValueError):
    """아직 지원하지 않거나 존재하지 않는 트리거. 빈 도구 목록으로 조용히 넘어가지 않는다."""


def _spec(name: str, description: str, args_model: type, is_write: bool) -> tuple[str, ToolSpec]:
    # TOOLS 딕셔너리를 (이름, 설명서) 쌍으로 만들기 위한 작은 도우미
    return name, ToolSpec(name=name, description=description, args_model=args_model,
                          is_write=is_write)


# 이름 -> 도구 설명서. description은 모델이 도구를 고르는 근거다
TOOLS: dict[str, ToolSpec] = dict([
    _spec("list_risky_tasks",
          "마감이 가깝거나 진행이 막힌 위험 할 일 목록을 조회한다. 점검을 시작할 때 먼저 쓴다.",
          ListRiskyTasksArgs, False),
    _spec("get_task_detail",
          "할 일 하나의 담당자, 마감, 단계, 진행 상태를 조회한다. 위험 할 일을 판단하기 전에 쓴다.",
          GetTaskDetailArgs, False),
    _spec("get_member_workload",
          "팀원별 현재 업무량과 남은 가용 시간을 조회한다. 담당 변경이나 재배분을 판단할 때 쓴다.",
          GetMemberWorkloadArgs, False),
    _spec("rank_assignees",
          "할 일 하나의 담당 후보를 Spring이 계산한 점수 순서로 조회한다. 점수는 직접 계산하지 않는다.",
          RankAssigneesArgs, False),
    _spec("send_message",
          "팀 대화에 메시지를 보낸다. FOLLOWUP은 담당자에게 진행을 묻는 질문(같은 사람에게 "
          "하루 1회까지), SUMMARY는 팀 전체 요약이다. 특정 담당자에게 묻는 것이면 FOLLOWUP, "
          "팀 전체 현황 공유면 SUMMARY를 고른다. 특정 팀원을 탓하는 말은 쓰지 않는다.",
          SendMessageArgs, True),
    _spec("save_reply_class",
          "팀원의 답장을 DONE, PROGRESS, BLOCKED, CANNOT 중 하나로 분류해 저장한다. "
          "답장이 들어온 실행에서만 쓴다.",
          SaveReplyClassArgs, True),
    _spec("propose_assignee",
          "할 일의 새 담당자를 후보에게 제안한다. 이유 문장을 함께 적으며 후보가 수락해야 바뀐다.",
          ProposeAssigneeArgs, True),
    _spec("create_reassign_vote",
          "위험한 할 일을 마감 연장, 담당 변경, 범위 축소 중에서 팀이 정하도록 투표를 만든다. "
          "선택지는 POSTPONE, HANDOVER, REDUCE_SCOPE를 각 1개씩 정확히 3개 넣는다. "
          "먼저 상세와 업무량을 조회한 뒤에 쓴다.",
          CreateReassignVoteArgs, True),
])

# 트리거 -> 허용 도구 이름. 순서는 모델에 노출하는 순서다
TRIGGER_TOOLS: dict[str, tuple[str, ...]] = {
    # 매시간 점검: 위험 할 일을 찾아 질문하거나 투표를 만든다
    "HOURLY": (
        "list_risky_tasks", "get_task_detail", "get_member_workload",
        "rank_assignees", "send_message", "create_reassign_vote",
    ),
    # 팀원 답장: 답장을 분류하고 후속 조치를 한다
    "REPLY": (
        "get_task_detail", "get_member_workload", "rank_assignees",
        "save_reply_class", "send_message", "create_reassign_vote",
    ),
    # 담당 제안 거절: 다른 후보를 찾아 다시 제안한다. 메시지·투표는 보이지 않는다
    "ASSIGNMENT_REJECTED": (
        "get_task_detail", "rank_assignees", "get_member_workload", "propose_assignee",
    ),
}


def tools_for(trigger: str) -> list[ToolSpec]:
    """트리거에 허용된 도구 설명서 목록을 허용표 순서대로 돌려준다.

    Raises:
        UnknownTriggerError: 허용표에 없는 트리거(대소문자도 구분한다)
    """
    names = TRIGGER_TOOLS.get(trigger)
    if names is None:
        raise UnknownTriggerError(f"지원하지 않는 트리거입니다: {trigger!r}")
    return [TOOLS[n] for n in names]
