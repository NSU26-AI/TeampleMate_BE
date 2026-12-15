import json
import math
from dataclasses import dataclass
from datetime import UTC, date, datetime, time, timedelta
from zoneinfo import ZoneInfo

from app.llm.client import LLMClient
from app.prompts import Prompt
from app.schemas.planning import (
    ConfirmedPlan,
    PlanConfirmation,
    PlanDraft,
    PlannedMilestone,
    PlannedTask,
    PlanRequest,
    SuggestedMilestone,
    SuggestedPlan,
)


class PlanConstraintError(ValueError):
    pass


class PlanWindowTooShort(PlanConstraintError):
    pass


class InvalidPlanSuggestion(ValueError):
    pass


@dataclass(frozen=True)
class Window:
    start: date
    end: date
    fixed_at: datetime | None
    fixed_title: str | None
    capacity: tuple[tuple[date, int], ...] | None


def _capacity(request: PlanRequest) -> dict[date, int] | None:
    if request.daily_availability is None:
        return None
    assert request.exam_week_percent is not None
    result: dict[date, int] = {}
    for entry in request.daily_availability:
        units = entry.available_minutes * (
            request.exam_week_percent if entry.exam_week else 100
        )
        if units:
            result[entry.on] = result.get(entry.on, 0) + units
    return result


def _window(
    start: date,
    end: date,
    fixed_at: datetime | None,
    title: str | None,
    capacity: dict[date, int] | None,
) -> Window:
    days = (
        None
        if capacity is None
        else tuple(
            sorted(
                (day, units) for day, units in capacity.items() if start <= day <= end
            )
        )
    )
    if days == ():
        raise PlanWindowTooShort("기간 안에 사용할 수 있는 시간이 없습니다")
    return Window(start, end, fixed_at, title, days)


def _split_windows(
    start: date, end: date, count: int, capacity: dict[date, int] | None
) -> list[Window]:
    if capacity is None:
        days = (end - start).days + 1
        return [
            _window(
                start + timedelta(days=days * i // count),
                start + timedelta(days=days * (i + 1) // count - 1),
                None,
                None,
                None,
            )
            for i in range(count)
        ]
    days = sorted(
        (day, units) for day, units in capacity.items() if start <= day <= end
    )
    if not days:
        raise PlanWindowTooShort("기간 안에 사용할 수 있는 시간이 없습니다")
    count = min(count, len(days))
    total = sum(units for _, units in days)
    cumulative = []
    for _, units in days:
        cumulative.append(units + (cumulative[-1] if cumulative else 0))
    boundaries = []
    previous_index = -1
    for part in range(1, count):
        candidates = range(previous_index + 1, len(days) - (count - part))
        index = min(candidates, key=lambda i: abs(cumulative[i] * count - total * part))
        boundaries.append(days[index][0])
        previous_index = index
    windows = []
    current = start
    for boundary in [*boundaries, end]:
        windows.append(_window(current, boundary, None, None, capacity))
        current = boundary + timedelta(days=1)
    return windows


def plan_windows(request: PlanRequest) -> list[Window]:
    zone = ZoneInfo(request.time_zone)
    assignment = request.assignment
    safe_at = (assignment.deadline_at.astimezone(UTC) - timedelta(days=2)).astimezone(
        zone
    )
    if request.start_on > safe_at.date():
        raise PlanWindowTooShort("최종 제출 여유 2일을 확보할 수 없습니다")
    capacity = _capacity(request)
    fixed = sorted(assignment.intermediate_deadlines, key=lambda d: d.due_at)
    windows: list[Window] = []
    start = request.start_on
    for item in fixed:
        due = item.due_at.astimezone(zone)
        if due.date() < start or due > safe_at:
            raise PlanWindowTooShort("고정 중간 마감이 계획 기간과 맞지 않습니다")
        windows.append(_window(start, due.date(), due, item.title, capacity))
        start = due.date() + timedelta(days=1)
    if start <= safe_at.date():
        days = (safe_at.date() - start).days + 1
        count = 1 if days < 4 or fixed else 2 if days < 8 else 3
        windows.extend(_split_windows(start, safe_at.date(), count, capacity))
    return windows


def _tasks(
    suggestion: SuggestedMilestone,
    window: Window,
    zone: ZoneInfo,
    safe_at: datetime,
    rubric_links: list[list[str]],
) -> list[PlannedTask]:
    days = (window.end - window.start).days + 1
    tasks = []
    for index, task in enumerate(suggestion.tasks):
        if window.capacity is None:
            due_day = window.start + timedelta(
                days=max(
                    0,
                    (days * (index + 1) + len(suggestion.tasks) - 1)
                    // len(suggestion.tasks)
                    - 1,
                )
            )
        else:
            target = sum(units for _, units in window.capacity) * (index + 1)
            cumulative = 0
            due_day = window.capacity[-1][0]
            for day, units in window.capacity:
                cumulative += units
                if cumulative * len(suggestion.tasks) >= target:
                    due_day = day
                    break
        due = datetime.combine(due_day, time(23, 59, 59), zone)
        if window.fixed_at is not None:
            due = min(due, window.fixed_at)
        due = min(due, safe_at)
        tasks.append(
            PlannedTask(
                title=task.title,
                description=task.description,
                dueAt=due,
                rubricItemIds=rubric_links[index],
            )
        )
    return tasks


def rubric_slots(request: PlanRequest, count: int) -> list[list[list[str]]]:
    rubric_ids = [item.id for item in request.assignment.rubric_items]
    per_milestone = max(2, min(4, math.ceil(len(rubric_ids) / count)))
    slots = [[] for _ in range(count * per_milestone)]
    for index, item_id in enumerate(rubric_ids):
        slots[index % len(slots)].append(item_id)
    if rubric_ids:
        for index, slot in enumerate(slots):
            if not slot:
                slot.append(rubric_ids[index % len(rubric_ids)])
    return [slots[i * per_milestone : (i + 1) * per_milestone] for i in range(count)]


def _check_suggestion(result: SuggestedPlan, slots: list[list[list[str]]]) -> None:
    if len(result.milestones) != len(slots):
        raise InvalidPlanSuggestion("마일스톤 수가 맞지 않습니다")
    if any(
        len(m.tasks) != len(s) for m, s in zip(result.milestones, slots, strict=True)
    ):
        raise InvalidPlanSuggestion("업무 수가 맞지 않습니다")


async def suggest_plan(
    llm: LLMClient, request: PlanRequest, *, prompt: Prompt
) -> PlanDraft:
    windows = plan_windows(request)
    assignment = request.assignment
    slots = rubric_slots(request, len(windows))
    rubrics = {r.id: r for r in assignment.rubric_items}
    facts = {
        "title": assignment.title,
        "goal": assignment.goal,
        "deliverables": [
            d.model_dump(mode="json", exclude={"id"}) for d in assignment.deliverables
        ],
        "milestones": [
            {
                "position": i,
                "fixedTitle": w.fixed_title,
                "tasks": [
                    {
                        "rubrics": [
                            {"title": rubrics[r].title, "criteria": rubrics[r].criteria}
                            for r in links
                        ]
                    }
                    for links in slots[i]
                ],
            }
            for i, w in enumerate(windows)
        ],
    }
    result = await llm.generate(
        instructions=prompt.text,
        input=json.dumps(facts, ensure_ascii=False),
        output_type=SuggestedPlan,
    )
    _check_suggestion(result, slots)
    zone = ZoneInfo(request.time_zone)
    safe_at = (assignment.deadline_at.astimezone(UTC) - timedelta(days=2)).astimezone(
        zone
    )
    milestones = []
    for index, (suggestion, window) in enumerate(
        zip(result.milestones, windows, strict=True)
    ):
        milestones.append(
            PlannedMilestone(
                title=window.fixed_title or suggestion.title,
                description=suggestion.description,
                startsOn=window.start,
                dueOn=window.end,
                fixedDeadline=window.fixed_at is not None,
                position=index,
                tasks=_tasks(suggestion, window, zone, safe_at, slots[index]),
            )
        )
    return PlanDraft(
        assignmentId=assignment.id,
        assignmentVersion=assignment.version,
        capacityMode=request.capacity_mode,
        milestones=milestones,
    )


def confirm_plan(confirmation: PlanConfirmation) -> ConfirmedPlan:
    request, plan = confirmation.request, confirmation.plan
    assignment = request.assignment
    windows = plan_windows(request)
    capacity_mode = request.capacity_mode
    if (
        plan.capacity_mode != capacity_mode
        or plan.assignment_id != assignment.id
        or plan.assignment_version != assignment.version
        or len(plan.milestones) != len(windows)
        or len(confirmation.milestones) != len(windows)
    ):
        raise PlanConstraintError("계획과 확정 과제 버전이 일치해야 합니다")
    edits = {edit.position: edit for edit in confirmation.milestones}
    if set(edits) != set(range(len(windows))):
        raise PlanConstraintError("마일스톤 순서가 올바르지 않습니다")
    zone = ZoneInfo(request.time_zone)
    safe_at = (assignment.deadline_at.astimezone(UTC) - timedelta(days=2)).astimezone(
        zone
    )
    result = []
    previous_end = None
    allowed = {r.id for r in assignment.rubric_items}
    for index, window in enumerate(windows):
        edit, original = edits[index], plan.milestones[index]
        if original.position != index or original.fixed_deadline != (
            window.fixed_at is not None
        ):
            raise PlanConstraintError("원본 마일스톤이 올바르지 않습니다")
        if (
            edit.starts_on < request.start_on
            or edit.starts_on > edit.due_on
            or (previous_end is not None and edit.starts_on <= previous_end)
            or edit.due_on > safe_at.date()
            or (window.fixed_at is not None and edit.due_on != window.end)
        ):
            raise PlanConstraintError("고정 마감과 제출 여유를 지켜야 합니다")
        if not 2 <= len(original.tasks) <= 4:
            raise PlanConstraintError("마일스톤마다 업무 2~4개가 필요합니다")
        for task in original.tasks:
            if (
                not set(task.rubric_item_ids) <= allowed
                or len(set(task.rubric_item_ids)) != len(task.rubric_item_ids)
                or (allowed and not task.rubric_item_ids)
            ):
                raise PlanConstraintError("평가 항목 연결이 올바르지 않습니다")
        revised = _window(
            edit.starts_on,
            edit.due_on,
            window.fixed_at,
            window.fixed_title,
            _capacity(request),
        )
        suggestion = SuggestedMilestone(
            title=edit.title, description=original.description, tasks=original.tasks
        )
        result.append(
            PlannedMilestone(
                title=edit.title,
                description=original.description,
                startsOn=edit.starts_on,
                dueOn=edit.due_on,
                fixedDeadline=window.fixed_at is not None,
                position=index,
                tasks=_tasks(
                    suggestion,
                    revised,
                    zone,
                    safe_at,
                    [t.rubric_item_ids for t in original.tasks],
                ),
            )
        )
        previous_end = edit.due_on
    return ConfirmedPlan(
        assignmentId=assignment.id,
        assignmentVersion=assignment.version,
        capacityMode=capacity_mode,
        milestones=result,
    )
