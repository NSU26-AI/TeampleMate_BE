import logging
from collections.abc import Awaitable
from typing import Annotated

from fastapi import APIRouter, Depends
from pydantic import Field

from app.config import Settings
from app.deps import get_llm_client, get_settings, require_service_token
from app.errors import ApiError
from app.llm.client import ExtractionFailedError, LLMClient
from app.nodes.assignment_extractor import run_assignment_extraction
from app.nodes.meeting_advisor import advise_meeting, draft_agenda
from app.nodes.plan_suggester import (
    InvalidPlanSuggestion,
    PlanConstraintError,
    PlanWindowTooShort,
    confirm_plan,
    suggest_plan,
)
from app.nodes.readiness_summary import summarize_readiness
from app.prompts import load_prompt
from app.schemas.planning import (
    AgendaDraft,
    AgendaDraftRequest,
    AssignmentConfirm,
    AssignmentDraft,
    AssignmentExtractRequest,
    ConfirmedPlan,
    MeetingAdvice,
    MeetingAdviceRequest,
    Model,
    PlanConfirmation,
    PlanDraft,
    PlanRequest,
    ReadinessRequest,
    ReadinessResult,
)

logger = logging.getLogger(__name__)
router = APIRouter(prefix="/internal/v1", dependencies=[Depends(require_service_token)])
LLM = Annotated[LLMClient, Depends(get_llm_client)]
Config = Annotated[Settings, Depends(get_settings)]


class GenerationResponse[T](Model):
    result: T
    model_id: str = Field(alias="modelId")
    prompt_version: str = Field(alias="promptVersion")
    schema_version: int = Field(default=1, alias="schemaVersion")


async def _generate[T](operation: Awaitable[T]) -> T:
    try:
        return await operation
    except (ExtractionFailedError, InvalidPlanSuggestion):
        raise ApiError(
            422, "EXTRACTION_FAILED", "AI 결과를 확인할 수 없습니다."
        ) from None
    except PlanWindowTooShort:
        raise ApiError(
            422, "PLAN_WINDOW_TOO_SHORT", "계획을 세울 시간이 부족합니다."
        ) from None
    except PlanConstraintError:
        raise ApiError(
            422, "VALIDATION_ERROR", "계획 마감과 기간을 확인해 주세요."
        ) from None
    except Exception as error:  # noqa: BLE001
        logger.warning("planning_model_failed error=%s", type(error).__name__)
        raise ApiError(
            503, "DEPENDENCY_UNAVAILABLE", "AI 모델을 사용할 수 없습니다."
        ) from None


@router.post("/assignment-extractions")
async def extract_assignment(
    request: AssignmentExtractRequest, llm: LLM, settings: Config
) -> GenerationResponse[AssignmentDraft]:
    prompt = load_prompt("assignment_extract", 1)
    result = await _generate(run_assignment_extraction(llm, request, prompt=prompt))
    if not any(
        (
            result.title,
            result.goal,
            result.deadline_at,
            result.intermediate_deadlines,
            result.deliverables,
            result.rubric_items,
        )
    ):
        raise ApiError(
            422, "EXTRACTION_FAILED", "과제 안내문에서 내용을 찾지 못했습니다."
        )
    return GenerationResponse(
        result=result, modelId=settings.model_id, promptVersion=prompt.prompt_version
    )


@router.post("/assignment-confirmations/validate")
async def validate_assignment(request: AssignmentConfirm) -> AssignmentConfirm:
    return request


@router.post("/plan-suggestions")
async def generate_plan(
    request: PlanRequest, llm: LLM, settings: Config
) -> GenerationResponse[PlanDraft]:
    prompt = load_prompt("plan_suggest", 1)
    result = await _generate(suggest_plan(llm, request, prompt=prompt))
    return GenerationResponse(
        result=result, modelId=settings.model_id, promptVersion=prompt.prompt_version
    )


@router.post("/plan-confirmations/validate")
async def validate_plan(request: PlanConfirmation) -> ConfirmedPlan:
    try:
        return confirm_plan(request)
    except PlanWindowTooShort:
        raise ApiError(
            422, "PLAN_WINDOW_TOO_SHORT", "계획을 세울 시간이 부족합니다."
        ) from None
    except PlanConstraintError:
        raise ApiError(
            422, "VALIDATION_ERROR", "계획 마감과 기간을 확인해 주세요."
        ) from None


@router.post("/agenda-drafts")
async def agenda_draft(request: AgendaDraftRequest) -> AgendaDraft:
    return draft_agenda(request)


@router.post("/meeting-advice")
async def meeting_advice(request: MeetingAdviceRequest) -> MeetingAdvice:
    return advise_meeting(request)


def require_rubric(request: ReadinessRequest) -> ReadinessRequest:
    if not request.items:
        raise ApiError(409, "RUBRIC_REQUIRED", "평가 항목이 필요합니다.")
    return request


@router.post("/readiness-summaries")
async def readiness_summary(
    request: Annotated[ReadinessRequest, Depends(require_rubric)],
    llm: LLM,
    settings: Config,
) -> GenerationResponse[ReadinessResult]:
    prompt = load_prompt("readiness_summary", 1)
    result = await _generate(summarize_readiness(llm, request, prompt=prompt))
    return GenerationResponse(
        result=result, modelId=settings.model_id, promptVersion=prompt.prompt_version
    )
