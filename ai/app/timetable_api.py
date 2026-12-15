import logging
from typing import Annotated

from fastapi import APIRouter, Depends

from app.config import Settings
from app.deps import get_llm_client, get_settings, require_service_token
from app.errors import ApiError
from app.llm.client import ExtractionFailedError, LLMClient
from app.nodes.timetable_parser import (
    TIMETABLE_PROMPT_VERSION,
    NoValidTimetableContentError,
    run_timetable_parse,
)
from app.prompts import load_prompt
from app.schemas.timetable import TimetableParseRequest, TimetableParseResponse

logger = logging.getLogger(__name__)
router = APIRouter(prefix="/internal/v1", dependencies=[Depends(require_service_token)])


@router.post("/timetable-parses")
async def parse_timetable(
    request: TimetableParseRequest,
    llm: Annotated[LLMClient, Depends(get_llm_client)],
    settings: Annotated[Settings, Depends(get_settings)],
) -> TimetableParseResponse:
    prompt = load_prompt("timetable_parse", TIMETABLE_PROMPT_VERSION)
    try:
        result = await run_timetable_parse(llm, request, prompt=prompt)
    except NoValidTimetableContentError:
        raise ApiError(
            422, "NO_VALID_CONTENT", "인식할 수 있는 수업이 없습니다."
        ) from None
    except ExtractionFailedError:
        raise ApiError(
            422, "EXTRACTION_FAILED", "시간표 인식 결과를 읽지 못했습니다."
        ) from None
    except Exception as error:  # noqa: BLE001
        # 원인을 가리려면 클래스 이름만으로는 부족하다. Gemini 오류(APIError)는 HTTP 코드와 상태 이름을 남긴다.
        # 메시지 본문과 이미지 내용은 개인정보가 섞일 수 있어 남기지 않고, 이미지 크기만 남긴다.
        logger.warning(
            "timetable_parse_failed error=%s code=%s status=%s mime=%s image_chars=%s",
            type(error).__name__,
            getattr(error, "code", None),
            getattr(error, "status", None),
            request.mime_type,
            len(request.image_base64),
        )
        raise ApiError(
            503, "DEPENDENCY_UNAVAILABLE", "AI 모델을 사용할 수 없습니다."
        ) from None
    logger.info(
        "timetable_parse_done model=%s prompt=%s",
        settings.model_id,
        prompt.prompt_version,
    )
    return TimetableParseResponse(
        events=result.events,
        modelId=settings.model_id,
        promptVersion=prompt.prompt_version,
    )
