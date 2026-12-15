import base64
import binascii
import warnings
from datetime import date
from io import BytesIO
from typing import Annotated, Literal
from zoneinfo import ZoneInfo, ZoneInfoNotFoundError

from PIL import Image, UnidentifiedImageError
from pydantic import (
    AfterValidator,
    AwareDatetime,
    BaseModel,
    ConfigDict,
    Field,
    model_validator,
)

MAX_FILE_BYTES = 20 * 1024 * 1024
MAX_IMAGE_BYTES = 10 * 1024 * 1024
MAX_TOTAL_BYTES = 40 * 1024 * 1024
MAX_ENCODED = 4 * ((MAX_FILE_BYTES + 2) // 3)


def _nonblank(value: str) -> str:
    value = value.strip()
    if not value:
        raise ValueError("빈 문자열은 허용되지 않습니다")
    return value


Text = Annotated[str, Field(max_length=4000), AfterValidator(_nonblank)]
Title = Annotated[str, Field(max_length=300), AfterValidator(_nonblank)]
Id = Annotated[str, Field(pattern=r"^[1-9][0-9]*$", max_length=19)]


class Model(BaseModel):
    model_config = ConfigDict(
        extra="forbid", populate_by_name=True, serialize_by_alias=True
    )


class SourceFile(Model):
    role: Literal["ASSIGNMENT", "RUBRIC"]
    mime_type: Literal["application/pdf", "image/png", "image/jpeg"] = Field(
        alias="mimeType"
    )
    content_base64: str = Field(
        alias="contentBase64", min_length=1, max_length=MAX_ENCODED, repr=False
    )

    def content(self) -> bytes:
        try:
            data = base64.b64decode(self.content_base64, validate=True)
        except (binascii.Error, ValueError):
            raise ValueError("올바른 base64 파일이 필요합니다") from None
        if not data or len(data) > MAX_FILE_BYTES:
            raise ValueError("파일 크기는 20 MiB 이하여야 합니다")
        return data

    @model_validator(mode="after")
    def check_format(self) -> "SourceFile":
        data = self.content()
        if self.mime_type == "application/pdf":
            if not data.startswith(b"%PDF-") or b"%%EOF" not in data[-1024:]:
                raise ValueError("PDF 형식을 확인해 주세요")
            return self
        if len(data) > MAX_IMAGE_BYTES:
            raise ValueError("이미지 크기는 10 MiB 이하여야 합니다")
        try:
            with warnings.catch_warnings():
                warnings.simplefilter("error", Image.DecompressionBombWarning)
                with Image.open(BytesIO(data)) as image:
                    expected = "PNG" if self.mime_type == "image/png" else "JPEG"
                    if image.format != expected or getattr(image, "n_frames", 1) != 1:
                        raise ValueError("이미지 형식을 확인해 주세요")
                    image.verify()
        except (
            UnidentifiedImageError,
            OSError,
            SyntaxError,
            Image.DecompressionBombError,
            Image.DecompressionBombWarning,
        ):
            raise ValueError("이미지를 읽을 수 없습니다") from None
        return self


class AssignmentExtractRequest(Model):
    source_text: (
        Annotated[str, Field(max_length=20000), AfterValidator(_nonblank)] | None
    ) = Field(default=None, alias="sourceText", repr=False)
    files: list[SourceFile] = Field(default_factory=list, max_length=4, repr=False)

    @model_validator(mode="after")
    def check_sources(self) -> "AssignmentExtractRequest":
        if self.source_text is None and not any(
            f.role == "ASSIGNMENT" for f in self.files
        ):
            raise ValueError("과제 안내문이 필요합니다")
        if sum(len(f.content()) for f in self.files) > MAX_TOTAL_BYTES:
            raise ValueError("전체 파일 크기는 40 MiB 이하여야 합니다")
        return self


class FixedDeadline(Model):
    title: Title
    due_at: AwareDatetime = Field(alias="dueAt")


class Deliverable(Model):
    id: Id | None = None
    title: Title
    description: Text | None = None


class RubricItem(Model):
    id: Id | None = None
    title: Title
    points: Annotated[float, Field(ge=0, allow_inf_nan=False)] | None = None
    criteria: Text | None = None


class ExtractedDeliverable(Model):
    title: Title
    description: Text | None


class ExtractedRubric(Model):
    title: Title
    points: Annotated[float, Field(ge=0, allow_inf_nan=False)] | None
    criteria: Text | None


class AssignmentDraft(Model):
    title: Title | None
    goal: Text | None
    deadline_at: AwareDatetime | None = Field(alias="deadlineAt")
    intermediate_deadlines: list[FixedDeadline] = Field(alias="intermediateDeadlines")
    deliverables: list[ExtractedDeliverable]
    rubric_items: list[ExtractedRubric] = Field(alias="rubricItems")


class AssignmentConfirm(Model):
    version: int = Field(ge=1, strict=True)
    title: Title
    goal: Text
    deadline_at: AwareDatetime = Field(alias="deadlineAt")
    intermediate_deadlines: list[FixedDeadline] = Field(
        alias="intermediateDeadlines", max_length=20
    )
    deliverables: list[Deliverable] = Field(max_length=50)
    rubric_items: list[RubricItem] = Field(alias="rubricItems", max_length=50)

    @model_validator(mode="after")
    def check_deadlines(self) -> "AssignmentConfirm":
        if any(d.due_at >= self.deadline_at for d in self.intermediate_deadlines):
            raise ValueError("중간 마감은 최종 마감보다 빨라야 합니다")
        for collection in (self.deliverables, self.rubric_items):
            ids = [item.id for item in collection if item.id is not None]
            if len(ids) != len(set(ids)):
                raise ValueError("항목 ID가 중복됩니다")
        return self


class ConfirmedAssignment(AssignmentConfirm):
    id: Id
    state: Literal["CONFIRMED"]


class DailyAvailability(Model):
    member_id: Id = Field(alias="memberId")
    on: date
    available_minutes: int = Field(alias="availableMinutes", ge=0, le=1440, strict=True)
    exam_week: bool = Field(alias="examWeek", strict=True)


class PlanRequest(Model):
    assignment: ConfirmedAssignment
    start_on: date = Field(alias="startOn")
    time_zone: str = Field(alias="timeZone")
    capacity_mode: Literal["AVAILABILITY", "CALENDAR"] = Field(alias="capacityMode")
    exam_week_percent: int | None = Field(
        default=None, alias="examWeekPercent", ge=0, le=99, strict=True
    )
    daily_availability: list[DailyAvailability] | None = Field(
        default=None, alias="dailyAvailability", max_length=10000
    )

    @model_validator(mode="after")
    def check_zone_and_ids(self) -> "PlanRequest":
        try:
            ZoneInfo(self.time_zone)
        except (ZoneInfoNotFoundError, ValueError):
            raise ValueError("유효한 IANA 시간대를 지정해 주세요") from None
        if self.capacity_mode == "AVAILABILITY":
            if self.daily_availability is None or self.exam_week_percent is None:
                raise ValueError("가용 시간과 시험 주간 비율이 필요합니다")
        elif self.daily_availability is not None or self.exam_week_percent is not None:
            raise ValueError("달력 모드에는 가용 시간 설정을 넣을 수 없습니다")
        if self.daily_availability is not None:
            keys = [(a.member_id, a.on) for a in self.daily_availability]
            if len(keys) != len(set(keys)):
                raise ValueError("팀원별 날짜 가용 시간이 중복됩니다")
        if any(r.id is None for r in self.assignment.rubric_items):
            raise ValueError("확정 평가 항목에는 ID가 필요합니다")
        return self


class SuggestedTask(Model):
    title: Title
    description: Text


class SuggestedMilestone(Model):
    title: Title
    description: Text
    tasks: list[SuggestedTask] = Field(min_length=2, max_length=4)


class SuggestedPlan(Model):
    milestones: list[SuggestedMilestone] = Field(min_length=1, max_length=23)


class PlannedTask(SuggestedTask):
    rubric_item_ids: list[Id] = Field(alias="rubricItemIds", max_length=50)
    due_at: AwareDatetime = Field(alias="dueAt")


class PlannedMilestone(Model):
    title: Title
    description: Text
    starts_on: date = Field(alias="startsOn")
    due_on: date = Field(alias="dueOn")
    fixed_deadline: bool = Field(alias="fixedDeadline")
    position: int = Field(ge=0)
    tasks: list[PlannedTask]


class PlanDraft(Model):
    assignment_id: Id = Field(alias="assignmentId")
    assignment_version: int = Field(alias="assignmentVersion", ge=1)
    scheduling_policy_version: Literal["capacity.v1"] = Field(
        default="capacity.v1", alias="schedulingPolicyVersion"
    )
    capacity_mode: Literal["AVAILABILITY", "CALENDAR"] = Field(alias="capacityMode")
    state: Literal["DRAFT"] = "DRAFT"
    milestones: list[PlannedMilestone]


class PlanDateEdit(Model):
    position: int = Field(ge=0)
    title: Title
    starts_on: date = Field(alias="startsOn")
    due_on: date = Field(alias="dueOn")


class PlanConfirmation(Model):
    plan: PlanDraft
    request: PlanRequest
    milestones: list[PlanDateEdit] = Field(min_length=1, max_length=23)


class DecisionForAgenda(Model):
    id: Id
    text: Text


class TaskForAgenda(Model):
    id: Id
    title: Title
    blocker: Text


class MilestoneForAgenda(Model):
    id: Id
    title: Title
    due_on: date = Field(alias="dueOn")


class AgendaDraftRequest(Model):
    today: date
    near_days: int = Field(alias="nearDays", ge=0, le=365, strict=True)
    deferred_decisions: list[DecisionForAgenda] = Field(
        alias="deferredDecisions", max_length=100
    )
    blocked_tasks: list[TaskForAgenda] = Field(alias="blockedTasks", max_length=100)
    open_milestones: list[MilestoneForAgenda] = Field(
        alias="openMilestones", max_length=100
    )
    first_meeting_after_plan_confirmation: bool = Field(
        default=False, alias="firstMeetingAfterPlanConfirmation"
    )

    @model_validator(mode="after")
    def unique_references(self) -> "AgendaDraftRequest":
        for items in (
            self.deferred_decisions,
            self.blocked_tasks,
            self.open_milestones,
        ):
            if len({item.id for item in items}) != len(items):
                raise ValueError("항목 ID가 중복됩니다")
        return self


class MeetingAdvicePolicy(Model):
    near_days: int = Field(alias="nearDays", ge=0, le=365, strict=True)
    meeting_interval_days: int = Field(
        alias="meetingIntervalDays", ge=1, le=365, strict=True
    )
    on_deferred: bool = Field(alias="onDeferred", strict=True)
    on_blocked: bool = Field(alias="onBlocked", strict=True)
    on_near_milestone: bool = Field(alias="onNearMilestone", strict=True)
    on_near_deadline: bool = Field(alias="onNearDeadline", strict=True)
    on_interval: bool = Field(alias="onInterval", strict=True)
    on_no_history: bool = Field(alias="onNoHistory", strict=True)


class MeetingAdviceRequest(Model):
    today: date
    policy: MeetingAdvicePolicy
    last_meeting_on: date | None = Field(alias="lastMeetingOn")
    deferred_decisions: list[DecisionForAgenda] = Field(
        alias="deferredDecisions", max_length=100
    )
    blocked_tasks: list[TaskForAgenda] = Field(alias="blockedTasks", max_length=100)
    open_milestones: list[MilestoneForAgenda] = Field(
        alias="openMilestones", max_length=100
    )
    final_due_on: date | None = Field(alias="finalDueOn")
    completed_task_count: int = Field(alias="completedTaskCount", ge=0, strict=True)
    total_task_count: int = Field(alias="totalTaskCount", ge=0, strict=True)

    @model_validator(mode="after")
    def validate_facts(self) -> "MeetingAdviceRequest":
        if self.last_meeting_on and self.last_meeting_on > self.today:
            raise ValueError("마지막 회의일은 오늘 이후일 수 없습니다")
        if self.completed_task_count > self.total_task_count:
            raise ValueError("완료 업무 수가 전체 업무 수보다 많습니다")
        for items in (
            self.deferred_decisions,
            self.blocked_tasks,
            self.open_milestones,
        ):
            if len({item.id for item in items}) != len(items):
                raise ValueError("항목 ID가 중복됩니다")
        return self


class AgendaItem(Model):
    kind: Literal[
        "DEFERRED_DECISION",
        "BLOCKED_TASK",
        "MILESTONE",
        "FINAL_DEADLINE",
        "TASK_ALLOCATION",
    ]
    reference_id: Id | None = Field(alias="referenceId")
    text: Text


class AgendaDraft(Model):
    items: list[AgendaItem]


class MeetingAdvice(Model):
    needs_meeting: bool = Field(alias="needsMeeting")
    reasons: list[
        Literal[
            "DEFERRED_DECISION",
            "BLOCKED_TASK",
            "NEAR_MILESTONE",
            "NEAR_DEADLINE",
            "MEETING_INTERVAL",
            "NO_MEETING_HISTORY",
        ]
    ]
    agenda: list[AgendaItem]
    progress_summary: Text = Field(alias="progressSummary")


class ReadinessItemInput(Model):
    rubric_item_id: Id = Field(alias="rubricItemId")
    title: Title
    completed_task_count: int = Field(alias="completedTaskCount", ge=0, strict=True)
    total_task_count: int = Field(alias="totalTaskCount", ge=0, strict=True)
    remaining_task_ids: list[Id] = Field(alias="remainingTaskIds", max_length=200)

    @model_validator(mode="after")
    def validate_counts(self) -> "ReadinessItemInput":
        if self.completed_task_count > self.total_task_count:
            raise ValueError("완료 업무 수가 전체 업무 수보다 많습니다")
        if len(set(self.remaining_task_ids)) != len(self.remaining_task_ids):
            raise ValueError("남은 업무 ID가 중복됩니다")
        if (
            len(self.remaining_task_ids)
            != self.total_task_count - self.completed_task_count
        ):
            raise ValueError("남은 업무 수가 완료 상태와 일치해야 합니다")
        return self


class ReadinessRequest(Model):
    items: list[ReadinessItemInput] = Field(max_length=50)

    @model_validator(mode="after")
    def unique_items(self) -> "ReadinessRequest":
        if len({i.rubric_item_id for i in self.items}) != len(self.items):
            raise ValueError("평가 항목 ID가 중복됩니다")
        return self


class ReadinessStatus(Model):
    rubric_item_id: Id = Field(alias="rubricItemId")
    title: Title
    status: Literal["EMPTY", "READY", "INSUFFICIENT"]
    completed_task_count: int = Field(alias="completedTaskCount")
    total_task_count: int = Field(alias="totalTaskCount")
    remaining_task_ids: list[Id] = Field(alias="remainingTaskIds")


class ReadinessSummary(Model):
    focus_rubric_item_ids: list[str] = Field(alias="focusRubricItemIds", max_length=50)


class ReadinessResult(Model):
    items: list[ReadinessStatus]
    summary: Text


class ConfirmedPlan(PlanDraft):
    state: Literal["CONFIRMED"] = "CONFIRMED"
