import logging
from typing import Annotated

from fastapi import APIRouter, Depends

from app.config import Settings
from app.deps import get_llm_client, get_settings, require_service_token
from app.errors import ApiError
from app.llm.client import ExtractionFailedError, LLMClient
from app.nodes.devil_cards import TooManyWindowReferences, generate_devil_cards
from app.prompts import load_prompt
from app.schemas.devil_cards import DevilCardsRequest, DevilCardsResponse

logger = logging.getLogger(__name__)
router = APIRouter(prefix="/internal/v1", dependencies=[Depends(require_service_token)])


@router.post("/devil-cards")
async def devil_cards(
    request: DevilCardsRequest,
    llm: Annotated[LLMClient, Depends(get_llm_client)],
    settings: Annotated[Settings, Depends(get_settings)],
) -> DevilCardsResponse:
    prompt = load_prompt("devil_cards", 1)
    try:
        return await generate_devil_cards(
            llm, request, prompt=prompt, model_id=settings.model_id
        )
    except TooManyWindowReferences:
        raise ApiError(
            400, "VALIDATION_ERROR", "검토할 발언 범위가 너무 큽니다."
        ) from None
    except ExtractionFailedError:
        raise ApiError(
            422, "EXTRACTION_FAILED", "질문 결과를 확인할 수 없습니다."
        ) from None
    except Exception as error:  # noqa: BLE001
        logger.warning("devil_cards_failed error=%s", type(error).__name__)
        raise ApiError(
            503, "DEPENDENCY_UNAVAILABLE", "AI 모델을 사용할 수 없습니다."
        ) from None
