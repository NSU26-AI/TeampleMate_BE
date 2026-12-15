"""FastAPI 앱 진입점.

`uvicorn app.main:app`으로 띄우면 uvicorn(톰캣 역할)이 아래 app 객체를 실행한다.
Spring의 main 클래스와 컨트롤러를 합친 파일이다. 주소는 아래와 같다.

    GET  /health                상태 확인
    POST /internal/v1/reviews   Spring이 부르는 규칙 초안 검토
                                토큰 확인(deps.py) → 본문 검증(schemas/review.py)
                                → run_review(nodes/reviewer.py)
    POST /internal/v1/complaint-classifications
                                Spring이 부르는 고충 분류
                                토큰 확인 → 본문 검증(schemas/classification.py)
                                → run_classification(nodes/classifier.py)
    POST /internal/v1/step-suggestions
                                Spring이 부르는 할 일 세부 단계 제안 (A060)
                                토큰 확인 → 본문 검증(schemas/step_suggestion.py)
                                → run_step_suggestion(nodes/step_suggester.py)
    POST /internal/v1/meetings/transcribe
                                회의 녹음 전사 (#81). 토큰 확인 → 내려받기·FFmpeg·CLOVA
                                → run_meeting_transcription(nodes/meeting_transcribe.py)
    POST /internal/v1/meetings/extract
                                전사문에서 회의록 초안 추출 (#81) → run_meeting_extraction
    POST /internal/v1/embeddings
                                글 목록의 임베딩 벡터 (회의 기억 검색용, #81)
    POST /internal/v1/runs      Spring이 부르는 팀 매니저 실행(트리거 발생 시)
                                토큰 확인 → 본문 검증(schemas/run.py)
                                → run_team_manager(nodes/team_manager.py)
    POST /internal/v1/runs/{runId}/resume
                                제보자 승인 뒤 멈춘 고충 실행을 이어 감 → resume_team_manager

검토·분류·단계 제안 결과의 저장과 게시 판단은 Spring의 일이다. 오류 응답 형식은 errors.py가 맡는다.
"""

import asyncio
import logging
from collections.abc import AsyncIterator, Awaitable, Callable
from contextlib import AsyncExitStack, asynccontextmanager
from typing import Annotated, Any

import httpx
import psycopg
from fastapi import Depends, FastAPI, Request
from google.genai import errors as genai_errors

from app.config import Settings
from app.deps import (
    get_checkpointer,
    get_embedding_client,
    get_http_client,
    get_llm_client,
    get_stt_client,
    get_transcribe_gate,
    get_transcribe_limits,
    get_settings,
    get_thread_locks,
    get_tool_client,
    require_service_token,
    try_open_checkpointer,
)
from app.devil_cards_api import router as devil_cards_router
from app.errors import ApiError, get_request_id, register_error_handlers
from app.graphs.locks import ThreadLocks
from app.graphs.team_manager import RunConflictError, StopReason
from app.llm import audio
from app.meeting_review_api import router as meeting_review_router
from app.llm.client import ExtractionFailedError, LLMClient
from app.llm.embedding import EmbeddingClient, EmbeddingFailedError
from app.llm.stt import ClovaSpeechClient, SttFailedError
from app.nodes.classifier import (
    CLASSIFY_PROMPT_VERSION,
    CLASSIFY_SCHEMA_VERSION,
    run_classification,
)
from app.nodes.meeting_extract import (
    MINUTES_EXTRACT_PROMPT_VERSION,
    MINUTES_EXTRACT_SCHEMA_VERSION,
    run_meeting_extraction,
)
from app.nodes.meeting_transcribe import (
    NoSpeechError,
    TranscribeLimits,
    run_meeting_transcription,
)
from app.nodes.reviewer import (
    REVIEW_PROMPT_VERSION,
    REVIEW_SCHEMA_VERSION,
    run_review,
)
from app.nodes.step_suggester import (
    STEP_SUGGEST_PROMPT_VERSION,
    STEP_SUGGEST_SCHEMA_VERSION,
    run_step_suggestion,
)
from app.nodes.team_manager import (
    TEAM_MANAGER_PROMPT_VERSION,
    UnsupportedRunError,
    resume_team_manager,
    run_team_manager,
)
from app.planning_api import router as planning_router
from app.prompts import load_prompt
from app.schemas.classification import ClassificationRequest, ClassificationResponse
from app.schemas.embedding import EmbeddingRequest, EmbeddingResponse
from app.schemas.meeting import (
    ExtractRequest,
    ExtractResponse,
    TranscribeRequest,
    TranscribeResponse,
)
from app.schemas.review import ReviewRequest, ReviewResponse
from app.schemas.run import RunRequest, RunResponse
from app.schemas.step_suggestion import StepSuggestionRequest, StepSuggestionResponse
from app.timetable_api import router as timetable_router
from app.tools.client import SpringToolClient
from app.tools.registry import UnknownTriggerError


def _configure_logging() -> None:
    """우리 코드(app.*)의 INFO 기록이 출력되게 한다.

    uvicorn은 자기 로거만 설정하므로 그대로 두면 app.*의 INFO는 버려진다. "app" 로거만
    건드리고 루트와 다른 라이브러리의 설정은 바꾸지 않는다.
    """
    # httpx는 요청마다 전체 URL을 INFO로 남긴다. 녹음 presigned URL의 서명(쿼리)이 로그에
    # 남지 않도록 WARNING 이상만 남긴다 (ai.md 6절, 이슈 #81)
    for noisy in ("httpx", "httpcore"):
        logging.getLogger(noisy).setLevel(logging.WARNING)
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

# Spring 도구 API 호출 한 번의 시간 제한(초). httpx 기본값(5초)은 쓰기 도구에 짧다
_SPRING_HTTP_TIMEOUT_SECONDS = 30.0


@asynccontextmanager
async def lifespan(application: FastAPI) -> AsyncIterator[None]:
    """앱 시작·종료 때 한 번 실행되는 준비·정리 코드(Spring의 @PostConstruct/@PreDestroy).

    앱 수명 동안 하나만 있어야 하는 것을 만들어 application.state에 둔다.
      - thread_locks: 같은 thread의 실행을 직렬로 만드는 잠금
      - http_client: Spring 도구 API용 HTTP 연결(재사용)
      - checkpointer: LangGraph 체크포인트 저장소(PostgresSaver)

    DB에 접속하지 못해도 서버는 뜬다. /health는 외부에 접속하지 않기 때문이다. 이때
    app.state에 checkpointer가 없고 get_checkpointer가 요청마다 503을 낸다. 접속 문자열에는 비밀번호가
    있으므로 예외는 클래스 이름만 로그에 남긴다.
    """
    application.state.thread_locks = ThreadLocks()
    # AsyncExitStack은 여러 자원을 열고, 종료 때 연 순서의 반대로 한꺼번에 닫아 준다.
    # 체크포인터를 나중에 다시 열 때(get_checkpointer)도 이 스택에 넣어 같이 닫는다
    async with AsyncExitStack() as stack:
        application.state.exit_stack = stack
        http_client = httpx.AsyncClient(timeout=_SPRING_HTTP_TIMEOUT_SECONDS)
        stack.push_async_callback(http_client.aclose)
        application.state.http_client = http_client

        # DATABASE_URL이 없으면 접속을 시도하지 않는다(테스트와 로컬 기동)
        database_url = get_settings().database_url
        if database_url:
            await try_open_checkpointer(application, database_url)
        try:
            yield
        finally:
            # 종료 후 닫힌 연결을 가리키지 않게 상태를 지운다(없으면 get_checkpointer가 503)
            for name in ("checkpointer", "http_client", "thread_locks", "exit_stack"):
                if hasattr(application.state, name):
                    delattr(application.state, name)


app = FastAPI(title="팀플메이트 AI 서버", lifespan=lifespan)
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


app.include_router(planning_router)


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


@app.post("/internal/v1/step-suggestions", dependencies=[Depends(require_service_token)])
async def create_step_suggestion(
    request: StepSuggestionRequest,
    llm: Annotated[LLMClient, Depends(get_llm_client)],
    settings: Annotated[Settings, Depends(get_settings)],
    http_request: Request,
) -> StepSuggestionResponse:
    """할 일의 제목·설명으로 세부 단계를 제안한다 (A060). 아무것도 저장하지 않는다.

    Raises:
        ApiError: 422 모델 답이 2번 모두 형식에 맞지 않음, 503 모델 호출 실패.
            어느 쪽도 빈 제안으로 바꿔 답하지 않는다
    """
    prompt = load_prompt("step_suggest", STEP_SUGGEST_PROMPT_VERSION)
    try:
        result = await run_step_suggestion(llm, request, prompt=prompt)
    except ExtractionFailedError as error:
        logger.warning(
            "step_suggestion_failed requestId=%s roomId=%s error=%s",
            get_request_id(http_request),
            request.room_id,
            type(error).__name__,
        )
        raise ApiError(422, error.code, "제안 결과를 읽지 못했습니다.") from None
    except Exception as error:
        logger.error(
            "step_suggestion_failed requestId=%s roomId=%s error=%s",
            get_request_id(http_request),
            request.room_id,
            _error_detail(error),
        )
        raise ApiError(
            503, "DEPENDENCY_UNAVAILABLE", "AI 모델을 사용할 수 없습니다."
        ) from None

    # 버전만 남긴다. 제목, 설명, 단계 문장은 남기지 않는다 (ai.md 6, 7절)
    logger.info(
        "step_suggestion_done requestId=%s roomId=%s model=%s prompt=%s schema=%s",
        get_request_id(http_request),
        request.room_id,
        settings.model_id,
        prompt.prompt_version,
        STEP_SUGGEST_SCHEMA_VERSION,
    )
    return StepSuggestionResponse(
        stepTexts=result.step_texts,
        modelId=settings.model_id,
        promptVersion=prompt.prompt_version,
    )


app.include_router(devil_cards_router)
app.include_router(meeting_review_router)


@app.post(
    "/internal/v1/meetings/transcribe", dependencies=[Depends(require_service_token)]
)
async def transcribe_meeting(
    request: TranscribeRequest,
    http: Annotated[httpx.AsyncClient, Depends(get_http_client)],
    stt: Annotated[ClovaSpeechClient, Depends(get_stt_client)],
    limits: Annotated[TranscribeLimits, Depends(get_transcribe_limits)],
    gate: Annotated[asyncio.Semaphore, Depends(get_transcribe_gate)],
    http_request: Request,
) -> TranscribeResponse:
    """회의 녹음(presigned URL)을 내려받아 변환·전사하고 발언 목록을 돌려준다. 저장하지 않는다.

    임시 파일은 요청이 끝나면(성공, 실패, 취소) 지워진다. 로그에는 URL과 전사문을 남기지 않는다.

    Raises:
        ApiError: 413 FILE_TOO_LARGE, 415 UNSUPPORTED_FILE_TYPE, 422 NO_VALID_CONTENT(발언 없음),
            503 DEPENDENCY_UNAVAILABLE(내려받기·FFmpeg·CLOVA 실패)
    """
    request_id = get_request_id(http_request)
    try:
        result = await run_meeting_transcription(
            http=http, stt=stt, url=request.url, limits=limits, gate=gate
        )
    except audio.MediaError as error:
        logger.warning("transcribe_failed requestId=%s code=%s", request_id, error.code)
        raise ApiError(error.status, error.code, "녹음 파일을 처리하지 못했습니다.") from None
    except NoSpeechError:
        logger.warning("transcribe_failed requestId=%s code=NO_VALID_CONTENT", request_id)
        raise ApiError(422, "NO_VALID_CONTENT", "녹음에서 발언을 찾지 못했습니다.") from None
    except SttFailedError:
        logger.error("transcribe_failed requestId=%s error=SttFailedError", request_id)
        raise ApiError(
            503, "DEPENDENCY_UNAVAILABLE", "음성 인식을 사용할 수 없습니다."
        ) from None

    # 발언 수와 엔진 버전만 남긴다. 전사문은 남기지 않는다 (ai.md 6절)
    logger.info(
        "transcribe_done requestId=%s utterances=%d engine=%s",
        request_id,
        len(result.utterances),
        result.engine_version,
    )
    return result


@app.post("/internal/v1/meetings/extract", dependencies=[Depends(require_service_token)])
async def extract_meeting(
    request: ExtractRequest,
    llm: Annotated[LLMClient, Depends(get_llm_client)],
    settings: Annotated[Settings, Depends(get_settings)],
    http_request: Request,
) -> ExtractResponse:
    """전사 발언 목록에서 요약·결정·할 일 후보를 뽑는다. 아무것도 저장하지 않는다.

    Raises:
        ApiError: 422 EXTRACTION_FAILED(모델 답이 2번 모두 형식에 맞지 않음),
            503 DEPENDENCY_UNAVAILABLE(모델 호출 실패)
    """
    prompt = load_prompt("minutes_extract", MINUTES_EXTRACT_PROMPT_VERSION)
    request_id = get_request_id(http_request)
    try:
        result = await run_meeting_extraction(llm, request, prompt=prompt)
    except ExtractionFailedError as error:
        logger.warning(
            "extract_failed requestId=%s error=%s", request_id, type(error).__name__
        )
        raise ApiError(422, error.code, "회의록 추출 결과를 읽지 못했습니다.") from None
    except Exception as error:
        logger.error(
            "extract_failed requestId=%s error=%s", request_id, _error_detail(error)
        )
        raise ApiError(
            503, "DEPENDENCY_UNAVAILABLE", "AI 모델을 사용할 수 없습니다."
        ) from None

    # 버전과 개수만 남긴다. 요약·결정·할 일 문장은 남기지 않는다 (ai.md 6, 7절)
    logger.info(
        "extract_done requestId=%s decisions=%d candidates=%d model=%s prompt=%s schema=%s",
        request_id,
        len(result.decisions),
        len(result.task_candidates),
        settings.model_id,
        prompt.prompt_version,
        MINUTES_EXTRACT_SCHEMA_VERSION,
    )
    return result


@app.post("/internal/v1/embeddings", dependencies=[Depends(require_service_token)])
async def create_embeddings(
    request: EmbeddingRequest,
    embedder: Annotated[EmbeddingClient, Depends(get_embedding_client)],
    http_request: Request,
) -> EmbeddingResponse:
    """글 목록을 임베딩 벡터로 바꾼다(회의 기억 검색용). 저장은 Spring이 한다.

    Raises:
        ApiError: 503 DEPENDENCY_UNAVAILABLE(모델 호출 실패, 응답이 요청과 맞지 않음)
    """
    request_id = get_request_id(http_request)
    try:
        vectors = await embedder.embed(request.texts)
    except EmbeddingFailedError:
        logger.error("embedding_failed requestId=%s error=EmbeddingFailedError", request_id)
        raise ApiError(
            503, "DEPENDENCY_UNAVAILABLE", "임베딩을 사용할 수 없습니다."
        ) from None
    except Exception as error:
        logger.error(
            "embedding_failed requestId=%s error=%s", request_id, _error_detail(error)
        )
        raise ApiError(
            503, "DEPENDENCY_UNAVAILABLE", "임베딩을 사용할 수 없습니다."
        ) from None
    logger.info(
        "embedding_done requestId=%s texts=%d model=%s",
        request_id,
        len(vectors),
        embedder.model,
    )
    return EmbeddingResponse(model=embedder.model, vectors=vectors)


async def _execute_run(
    runner: Callable[..., Awaitable[StopReason]],
    *,
    request: RunRequest,
    llm: LLMClient,
    tool_client: SpringToolClient,
    checkpointer: Any,
    locks: ThreadLocks,
    settings: Settings,
    http_request: Request,
) -> RunResponse:
    """실행 시작(run_team_manager)과 재개(resume_team_manager)가 함께 쓰는 처리와 오류 매핑."""
    prompt = load_prompt("team_manager", TEAM_MANAGER_PROMPT_VERSION)
    try:
        stop_reason = await runner(
            llm=llm,
            tool_client=tool_client,
            checkpointer=checkpointer,
            request=request,
            prompt=prompt,
            locks=locks,
        )
    except (UnknownTriggerError, UnsupportedRunError) as error:
        # 거절 이유는 클래스 이름만 남긴다(메시지에 트리거 값이 들어 있을 수 있다)
        logger.warning(
            "run_rejected requestId=%s runId=%s error=%s",
            get_request_id(http_request),
            request.run_id,
            type(error).__name__,
        )
        raise ApiError(
            422, "UNSUPPORTED_TRIGGER", "지원하지 않는 실행입니다."
        ) from None
    except ExtractionFailedError as error:
        logger.warning(
            "run_failed requestId=%s runId=%s error=%s",
            get_request_id(http_request),
            request.run_id,
            type(error).__name__,
        )
        raise ApiError(422, error.code, "모델 답을 읽지 못했습니다.") from None
    except RunConflictError as error:
        # 이미 쓴 run_id 등. 같은 요청을 다시 보내도 같은 결과이므로 Spring이 재시도하지 않게 409
        logger.warning(
            "run_conflict requestId=%s runId=%s error=%s",
            get_request_id(http_request),
            request.run_id,
            type(error).__name__,
        )
        raise ApiError(
            409, "INVALID_STATE", "이 실행은 이미 시작했거나 대상이 맞지 않습니다."
        ) from None
    except (httpx.HTTPError, genai_errors.APIError, psycopg.Error) as error:
        # 의존 서비스(Spring 도구 API, Gemini, PostgreSQL) 쪽 문제. 메시지는 남기지 않는다
        logger.error(
            "run_failed requestId=%s runId=%s error=%s",
            get_request_id(http_request),
            request.run_id,
            _error_detail(error),
        )
        raise ApiError(
            503, "DEPENDENCY_UNAVAILABLE", "의존 서비스를 사용할 수 없습니다."
        ) from None
    except Exception as error:
        # 예상하지 못한 예외. 메시지·스택에 context 값이 섞일 수 있어 클래스 이름만 남긴다
        logger.error(
            "run_failed requestId=%s runId=%s error=%s",
            get_request_id(http_request),
            request.run_id,
            _error_detail(error),
        )
        raise ApiError(500, "INTERNAL_ERROR", "요청을 처리하지 못했습니다.") from None

    # runId, 끝난 이유, 버전만 남긴다. context 값과 프롬프트는 남기지 않는다 (ai.md 6, 7절)
    logger.info(
        "run_done runId=%s stopReason=%s model=%s prompt=%s",
        request.run_id,
        stop_reason,
        settings.model_id,
        prompt.prompt_version,
    )
    return RunResponse(
        stopReason=stop_reason,
        modelId=settings.model_id,
        promptVersion=prompt.prompt_version,
    )


app.include_router(timetable_router)


@app.post("/internal/v1/runs", dependencies=[Depends(require_service_token)])
async def create_run(
    request: RunRequest,
    llm: Annotated[LLMClient, Depends(get_llm_client)],
    tool_client: Annotated[SpringToolClient, Depends(get_tool_client)],
    checkpointer: Annotated[Any, Depends(get_checkpointer)],
    locks: Annotated[ThreadLocks, Depends(get_thread_locks)],
    settings: Annotated[Settings, Depends(get_settings)],
    http_request: Request,
) -> RunResponse:
    """팀 매니저를 한 번 실행한다. 한도를 넘겨 끝난 것도 오류가 아니라 200이다.

    고충 실행이 검토를 통과해 제보자 승인을 기다리면 stopReason은 INTERRUPTED다.

    Raises:
        ApiError: 422 UNSUPPORTED_TRIGGER(모르거나 미지원 트리거, COMPLAINT_BATCH 외 PRIVATE 실행),
            422 EXTRACTION_FAILED(모델 답이 2번 모두 형식에 맞지 않음),
            409 INVALID_STATE(이미 쓴 run_id 등), 503 Spring·모델·DB 불가, 500 예상 못 한 오류. 응답에는 프롬프트와 스택, context 값을 넣지 않는다
    """
    return await _execute_run(
        run_team_manager, request=request, llm=llm, tool_client=tool_client,
        checkpointer=checkpointer, locks=locks, settings=settings, http_request=http_request,
    )


@app.post("/internal/v1/runs/{run_id}/resume", dependencies=[Depends(require_service_token)])
async def resume_run(
    run_id: str,
    request: RunRequest,
    llm: Annotated[LLMClient, Depends(get_llm_client)],
    tool_client: Annotated[SpringToolClient, Depends(get_tool_client)],
    checkpointer: Annotated[Any, Depends(get_checkpointer)],
    locks: Annotated[ThreadLocks, Depends(get_thread_locks)],
    settings: Annotated[Settings, Depends(get_settings)],
    http_request: Request,
) -> RunResponse:
    """제보자 승인 뒤 멈춘 고충 실행을 이어 간다. 본문은 시작 요청에 승인된 제안을 더한 RunRequest다.

    승인 사실은 Spring이 DB 기록으로 확인한 뒤 이 API를 부른다(ai.md 4절).

    Raises:
        ApiError: 409 INVALID_STATE(경로와 본문의 runId가 다름, 승인 대기 중인 그 실행이 없음),
            그 밖은 POST /runs와 같다
    """
    if run_id != request.run_id:
        # 다른 실행을 재개하는 요청을 막는다. 아무것도 부르기 전에 거절한다
        raise ApiError(409, "INVALID_STATE", "경로와 본문의 runId가 다릅니다.")
    return await _execute_run(
        resume_team_manager, request=request, llm=llm, tool_client=tool_client,
        checkpointer=checkpointer, locks=locks, settings=settings, http_request=http_request,
    )
