"""FastAPI 앱 진입점.

`uvicorn app.main:app`으로 띄우면 uvicorn(톰캣 역할)이 아래 app 객체를 실행한다.
Spring의 main 클래스와 컨트롤러를 합친 파일이다. 주소는 세 개다.

    GET  /health                상태 확인
    POST /internal/v1/reviews   Spring이 부르는 규칙 초안 검토
                                토큰 확인(deps.py) → 본문 검증(schemas/review.py)
                                → run_review(nodes/reviewer.py)
    POST /internal/v1/complaint-classifications
                                Spring이 부르는 고충 분류
                                토큰 확인 → 본문 검증(schemas/classification.py)
                                → run_classification(nodes/classifier.py)

검토·분류 결과의 저장과 게시 판단은 Spring의 일이다. 오류 응답 형식은 errors.py가 맡는다.
"""

import logging
from typing import Annotated

from fastapi import Depends, FastAPI, Request
from google.genai import errors as genai_errors

from app.config import Settings
from app.deps import get_llm_client, get_settings, require_service_token
from app.errors import ApiError, get_request_id, register_error_handlers
from app.llm.client import ExtractionFailedError, LLMClient
from app.nodes.classifier import (
    CLASSIFY_PROMPT_VERSION,
    CLASSIFY_SCHEMA_VERSION,
    run_classification,
)
from app.nodes.reviewer import (
    REVIEW_PROMPT_VERSION,
    REVIEW_SCHEMA_VERSION,
    run_review,
)
from app.prompts import load_prompt
from app.schemas.classification import ClassificationRequest, ClassificationResponse
from app.schemas.review import ReviewRequest, ReviewResponse


def _configure_logging() -> None:
    """우리 코드(app.*)의 INFO 기록이 출력되게 한다.

    uvicorn은 자기 로거만 설정하므로 그대로 두면 app.*의 INFO는 버려진다. "app" 로거만
    건드리고 루트와 다른 라이브러리의 설정은 바꾸지 않는다.
    """
    app_logger = logging.getLogger("app")
    app_logger.setLevel(logging.INFO)
    # 모듈을 다시 읽어도 같은 줄이 두 번 찍히지 않게 한 번만 붙인다
    if not app_logger.handlers:
        handler = logging.StreamHandler()
        handler.setFormatter(
            logging.Formatter("%(asctime)s %(levelname)s %(name)s %(message)s")
        )
        app_logger.addHandler(handler)


_configure_logging()
logger = logging.getLogger(__name__)

app = FastAPI(title="팀플메이트 AI 서버")
register_error_handlers(app)


# @app.get("/health")는 Spring의 @GetMapping("/health")
@app.get("/health")
async def health() -> dict[str, str]:
    """상태 확인. 외부 서비스에 접속하지 않는다."""
    # 딕셔너리를 돌려주면 FastAPI가 JSON으로 바꿔 준다
    return {"status": "ok"}


def _error_detail(error: Exception) -> str:
    """모델 호출 실패를 로그에 적을 글로 바꾼다.

    SDK 예외의 메시지와 스택에는 보낸 내용(초안, 고충 원문)이 들어 있을 수 있어 클래스 이름만
    남긴다. Gemini의 오류 응답이면 숫자 코드(429 한도 초과, 400 키 오류 등)를 덧붙인다.
    """
    detail = type(error).__name__
    if isinstance(error, genai_errors.APIError) and isinstance(error.code, int):
        detail += f" code={error.code}"
    return detail


# dependencies에 적은 검사는 다른 주입과 본문 검증 결과보다 먼저 처리된다.
# 그래서 토큰이 틀린 요청은 키 설정이나 본문의 필드 오류와 상관없이 401이다.
# 예외: 본문을 JSON으로 읽지 못하면 FastAPI가 인증보다 먼저 400으로 거절한다
@app.post("/internal/v1/reviews", dependencies=[Depends(require_service_token)])
async def create_review(
    request: ReviewRequest,  # BaseModel 타입의 인자는 요청 본문이다 (@RequestBody @Valid)
    llm: Annotated[LLMClient, Depends(get_llm_client)],
    settings: Annotated[Settings, Depends(get_settings)],
    http_request: Request,  # 요청 ID를 꺼내는 데 쓴다 (HttpServletRequest)
) -> ReviewResponse:
    """규칙 제안 초안 하나를 검토한다 (PRD F-20). 실패 판정도 200이다.

    Raises:
        ApiError: 422 모델 답이 2번 모두 형식에 맞지 않음, 503 모델 호출 실패.
            어느 쪽도 판정이 아니므로 Spring은 통과로 기록하면 안 된다
    """
    prompt = load_prompt("review", REVIEW_PROMPT_VERSION)
    try:
        result = await run_review(llm, request, prompt=prompt)
    except ExtractionFailedError as error:
        logger.warning(
            "review_failed requestId=%s proposalId=%s error=%s",
            get_request_id(http_request),
            request.proposal_id,
            type(error).__name__,
        )
        raise ApiError(
            422, error.code, "검토 결과를 읽지 못했습니다."
        ) from None
    except Exception as error:
        # from None은 원래 예외를 새 예외에 연결하지 않는다
        logger.error(
            "review_failed requestId=%s proposalId=%s error=%s",
            get_request_id(http_request),
            request.proposal_id,
            _error_detail(error),
        )
        raise ApiError(
            503, "DEPENDENCY_UNAVAILABLE", "AI 모델을 사용할 수 없습니다."
        ) from None

    # 어떤 모델·프롬프트·스키마의 판정인지 남긴다 (ai.md 7절). 초안과 근거는 남기지 않는다
    logger.info(
        "review_done proposalId=%s passed=%s model=%s prompt=%s schema=%s",
        request.proposal_id,
        result.passed,
        settings.model_id,
        prompt.prompt_version,
        REVIEW_SCHEMA_VERSION,
    )
    return ReviewResponse(
        passed=result.passed,
        failureReasons=result.failure_reasons,
        modelId=settings.model_id,
        promptVersion=prompt.prompt_version,
    )


@app.post(
    "/internal/v1/complaint-classifications",
    dependencies=[Depends(require_service_token)],
)
async def create_complaint_classification(
    request: ClassificationRequest,
    llm: Annotated[LLMClient, Depends(get_llm_client)],
    settings: Annotated[Settings, Depends(get_settings)],
    http_request: Request,
) -> ClassificationResponse:
    """1:1로 들어온 고충 한 건을 유형, 요약, 심각 여부로 분류한다.

    Raises:
        ApiError: 422 모델 답이 2번 모두 형식에 맞지 않음, 503 모델 호출 실패.
            어느 쪽도 분류 결과가 아니다
    """
    prompt = load_prompt("classify", CLASSIFY_PROMPT_VERSION)
    try:
        result = await run_classification(llm, request, prompt=prompt)
    except ExtractionFailedError as error:
        logger.warning(
            "classification_failed requestId=%s complaintId=%s error=%s",
            get_request_id(http_request),
            request.complaint_id,
            type(error).__name__,
        )
        raise ApiError(422, error.code, "분류 결과를 읽지 못했습니다.") from None
    except Exception as error:
        logger.error(
            "classification_failed requestId=%s complaintId=%s error=%s",
            get_request_id(http_request),
            request.complaint_id,
            _error_detail(error),
        )
        raise ApiError(
            503, "DEPENDENCY_UNAVAILABLE", "AI 모델을 사용할 수 없습니다."
        ) from None

    # 버전만 남긴다. 원문, 요약, 유형, 심각 여부는 남기지 않는다 (ai.md 6, 7절)
    logger.info(
        "classification_done complaintId=%s model=%s prompt=%s schema=%s",
        request.complaint_id,
        settings.model_id,
        prompt.prompt_version,
        CLASSIFY_SCHEMA_VERSION,
    )
    return ClassificationResponse(
        category=result.category,
        summary=result.summary,
        serious=result.serious,
        modelId=settings.model_id,
        promptVersion=prompt.prompt_version,
    )
