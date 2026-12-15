"""팀 매니저가 쓸 수 있는 등록 도구 15개와 트리거별 허용 목록.

흐름: 그래프가 실행을 시작할 때 tools_for(trigger)로 그 트리거에 허용된 ToolSpec만 골라
LLM에 노출한다(ai.md 3절: 16개를 모두 주지 않는다). 허용되지 않은 도구는 모델이 이름을
지어 불러도 그래프가 거절한다.

고충 도구 3개(review_proposal, send_private_message, create_rule_vote)는 COMPLAINT_BATCH에만
둔다. 고충 접수 직후의 다른 실행에서 규칙 투표를 열 수 없어야 한다(CLAUDE.md 7절). 이 3개 중
review_proposal은 Spring 도구 API가 아니라 app/tools/complaint.py가 A106·A107로 나눠 부른다.

회의 도구 2개(get_attendance_stats, search_memory)는 #91에서 등록만 했고 어떤 트리거에도 아직
허용되지 않았다. 허용 목록·프롬프트를 바꾸면 ai-eval 재검증이 필요하므로 트리거 결정은 이슈 #66에서 한다.

방 상태·회의 제안 도구 2개(get_room_status A090, propose_meeting A103)도 #113에서 등록만 했고
어떤 트리거에도 허용되지 않았다(프롬프트 불변, 시연 재현성).

범위 밖: 나머지 A 소유 도구 2개(find_meeting_slots, get_rubric_readiness)는 Spring 쪽 테이블이
없어 이 등록부에 넣지 않는다. 쓰기 여부(is_write)는 Spring @AgentTool(write=...)와 같아야 하며
도구 8회·쓰기 3회 한도를 세는 기준이다.
"""

from app.schemas.tools import (
    CreateReassignVoteArgs,
    CreateRuleVoteArgs,
    GetAttendanceStatsArgs,
    GetMemberWorkloadArgs,
    GetRoomStatusArgs,
    GetTaskDetailArgs,
    ListRiskyTasksArgs,
    ProposeAssigneeArgs,
    ProposeMeetingArgs,
    RankAssigneesArgs,
    ReviewProposalArgs,
    SaveReplyClassArgs,
    SearchMemoryArgs,
    SendMessageArgs,
    SendPrivateMessageArgs,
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
    # 검토는 쓰기 3회에 들지 않는다(API 명세 6절). Spring @AgentTool도 write=false다
    _spec("review_proposal",
          "규칙 문구와 선택지 2~3개를 저장하고 독립 검토를 받는다. 실패하면 이유를 반영해 다시 부른다.",
          ReviewProposalArgs, False),
    _spec("send_private_message",
          "고충을 말한 본인에게만 1:1로 답장한다. 팀에 올리지 않고 본인에게 알려야 할 때 쓴다.",
          SendPrivateMessageArgs, True),
    _spec("create_rule_vote",
          "제보자가 승인한 규칙 제안으로 팀 투표를 연다. 승인되었다는 안내를 받은 뒤에 쓴다.",
          CreateRuleVoteArgs, True),
    # 회의 도구(#91): 등록만 됐고 TRIGGER_TOOLS에는 없다. 조회 전용이라 쓰기 3회에 들지 않는다
    _spec("get_attendance_stats",
          "기간 안 회의의 지각·미체크 출석 통계를 조회한다(멤버별 수치 없음).",
          GetAttendanceStatsArgs, False),
    _spec("search_memory",
          "지난 회의의 확정된 결정과 근거 발언을 검색한다.",
          SearchMemoryArgs, False),
    # 방 상태·회의 제안(#113): 등록만 됐고 TRIGGER_TOOLS에는 없다. propose_meeting만 쓰기다
    _spec("get_room_status",
          "방의 현재 상태를 조회한다.",
          GetRoomStatusArgs, False),
    _spec("propose_meeting",
          "팀에 회의를 제안한다. 제안 이유와 안건 목록을 적는다.",
          ProposeMeetingArgs, True),
])

# 트리거 -> 허용 도구 이름. 순서는 모델에 노출하는 순서다
TRIGGER_TOOLS: dict[str, tuple[str, ...]] = {
    # 매시간 점검: 위험 할 일을 찾아 질문까지만 한다. 재배분 투표는 답장 실행에서 만든다
    "HOURLY": ("list_risky_tasks", "get_task_detail", "send_message"),
    # 팀원 답장: 답장을 분류하고 후속 조치를 한다
    "REPLY": (
        "get_task_detail", "get_member_workload", "rank_assignees",
        "save_reply_class", "send_message", "create_reassign_vote",
    ),
    # 담당 제안 거절: 다른 후보를 찾아 다시 제안한다. 메시지·투표는 보이지 않는다
    "ASSIGNMENT_REJECTED": (
        "get_task_detail", "rank_assignees", "get_member_workload", "propose_assignee",
    ),
    # 회의 정리 후(회의록 확정, #85): 담당 제안이 필요한 할 일에 후보를 제안한다. 메시지·투표는 없다.
    # 프롬프트 v3는 rank_assignees와 propose_assignee만 쓰게 한다(할 일 3건이면 6회로 도구 8회 한도 안)
    "MINUTES_READY": (
        "get_task_detail", "rank_assignees", "get_member_workload", "propose_assignee",
    ),
    # 고충 처리: 데이터 확인 → 규칙 초안 검토 → 본인 답장 또는 (승인 뒤) 투표. 팀 메시지는 없다
    "COMPLAINT_BATCH": (
        "list_risky_tasks", "get_member_workload", "review_proposal",
        "send_private_message", "create_rule_vote",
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
