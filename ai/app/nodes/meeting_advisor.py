from datetime import timedelta

from app.schemas.planning import (
    AgendaDraft,
    AgendaDraftRequest,
    AgendaItem,
    MeetingAdvice,
    MeetingAdviceRequest,
)


def draft_agenda(request: AgendaDraftRequest | MeetingAdviceRequest) -> AgendaDraft:
    agenda = []
    for decision in request.deferred_decisions:
        agenda.append(
            AgendaItem(
                kind="DEFERRED_DECISION",
                referenceId=decision.id,
                text=f"보류한 결정 논의: {decision.text}"[:4000],
            )
        )
    for task in request.blocked_tasks:
        agenda.append(
            AgendaItem(
                kind="BLOCKED_TASK",
                referenceId=task.id,
                text=f"차단 업무 해결 논의: {task.title} — {task.blocker}"[:4000],
            )
        )
    near_days = (
        request.near_days
        if isinstance(request, AgendaDraftRequest)
        else request.policy.near_days
    )
    near_until = request.today + timedelta(days=near_days)
    near = sorted(
        (m for m in request.open_milestones if m.due_on <= near_until),
        key=lambda m: (m.due_on, m.id),
    )
    for milestone in near:
        agenda.append(
            AgendaItem(
                kind="MILESTONE",
                referenceId=milestone.id,
                text=f"마일스톤 점검: {milestone.title} ({milestone.due_on})",
            )
        )
    if (
        isinstance(request, AgendaDraftRequest)
        and request.first_meeting_after_plan_confirmation
    ):
        agenda.append(
            AgendaItem(kind="TASK_ALLOCATION", referenceId=None, text="할 일 나누기")
        )
    return AgendaDraft(items=agenda)


def advise_meeting(request: MeetingAdviceRequest) -> MeetingAdvice:
    agenda = draft_agenda(request).items
    reasons = []
    if request.policy.on_deferred and request.deferred_decisions:
        reasons.append("DEFERRED_DECISION")
    if request.policy.on_blocked and request.blocked_tasks:
        reasons.append("BLOCKED_TASK")
    if request.policy.on_near_milestone and any(
        item.kind == "MILESTONE" for item in agenda
    ):
        reasons.append("NEAR_MILESTONE")
    if (
        request.policy.on_near_deadline
        and request.final_due_on
        and request.final_due_on
        <= request.today + timedelta(days=request.policy.near_days)
    ):
        reasons.append("NEAR_DEADLINE")
        agenda.append(
            AgendaItem(
                kind="FINAL_DEADLINE",
                referenceId=None,
                text=f"최종 마감 점검 ({request.final_due_on})",
            )
        )
    if request.last_meeting_on is None and request.policy.on_no_history:
        reasons.append("NO_MEETING_HISTORY")
    elif (
        request.last_meeting_on is not None
        and request.policy.on_interval
        and (request.today - request.last_meeting_on).days
        >= request.policy.meeting_interval_days
    ):
        reasons.append("MEETING_INTERVAL")
    return MeetingAdvice(
        needsMeeting=bool(reasons),
        reasons=reasons,
        agenda=agenda,
        progressSummary=f"전체 {request.total_task_count}개 중 {request.completed_task_count}개 완료했습니다.",
    )
