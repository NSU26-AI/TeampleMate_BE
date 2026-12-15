"""회의 화자 후보·과거 결정 충돌 검토 API (#102)."""

import logging
from typing import Annotated

from fastapi import APIRouter, Depends

from app.config import Settings
from app.deps import get_llm_client, get_settings, require_service_token
from app.errors import ApiError
from app.llm.client import ExtractionFailedError, LLMClient
from app.nodes.meeting_review import infer_speaker_candidates, review_decision_conflicts
from app.prompts import load_prompt
from app.schemas.meeting_review import (
    ConflictReviewRequest,
    ConflictReviewResponse,
    SpeakerGuessRequest,
    SpeakerGuessResponse,
)

logger = logging.getLogger(__name__)
router = APIRouter(prefix="/internal/v1", dependencies=[Depends(require_service_token)])


@router.post("/meetings/speaker-guesses")
async def speaker_guesses(
    request: SpeakerGuessRequest,
    llm: Annotated[LLMClient, Depends(get_llm_client)],
    settings: Annotated[Settings, Depends(get_settings)],
) -> SpeakerGuessResponse:
    prompt = load_prompt("speaker_guess", 1)
    try:
        result = await infer_speaker_candidates(llm, request, prompt=prompt)
    except ExtractionFailedError:
        raise ApiError(422, "EXTRACTION_FAILED", "화자 후보를 확인할 수 없습니다.") from None
    except Exception as error:  # noqa: BLE001
        logger.warning("speaker_guess_failed error=%s", type(error).__name__)
        raise ApiError(503, "DEPENDENCY_UNAVAILABLE", "AI 모델을 사용할 수 없습니다.") from None
    logger.info(
        "speaker_guess_done speakers=%d proposed=%d model=%s prompt=%s",
        len(result.guesses),
        sum(item.member_id is not None for item in result.guesses),
        settings.model_id,
        prompt.prompt_version,
    )
    return result


@router.post("/meetings/decision-conflicts")
async def decision_conflicts(
    request: ConflictReviewRequest,
    llm: Annotated[LLMClient, Depends(get_llm_client)],
    settings: Annotated[Settings, Depends(get_settings)],
) -> ConflictReviewResponse:
    prompt = load_prompt("decision_conflict", 1)
    try:
        result = await review_decision_conflicts(llm, request, prompt=prompt)
    except ExtractionFailedError:
        raise ApiError(422, "EXTRACTION_FAILED", "충돌 후보를 확인할 수 없습니다.") from None
    except Exception as error:  # noqa: BLE001
        logger.warning("decision_conflict_failed error=%s", type(error).__name__)
        raise ApiError(503, "DEPENDENCY_UNAVAILABLE", "AI 모델을 사용할 수 없습니다.") from None
    logger.info(
        "decision_conflict_done roomId=%s currentMeetingId=%s decisions=%d candidates=%d model=%s prompt=%s",
        request.room_id,
        request.current_meeting_id,
        len(request.decisions),
        len(result.conflicts),
        settings.model_id,
        prompt.prompt_version,
    )
    return result
