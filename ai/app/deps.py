"""FastAPI Depends로 주입하는 것들 (설정, 서비스 인증, LLM·Spring 클라이언트, 체크포인터, 잠금).

app/main.py의 엔드포인트가 Depends(...)로 받는다. Spring의 빈 주입에 해당하고, 테스트는
app.dependency_overrides로 이 함수들을 바꿔 끼운다.

앱 수명 동안 하나만 있어야 하는 것(HTTP 연결, 체크포인터 연결, thread 잠금)은 main.py의
lifespan이 app.state에 두고, 여기 함수는 request.app.state에서 꺼내 준다.
"""

import asyncio
import logging
import secrets
from contextlib import AsyncExitStack
from functools import lru_cache
from typing import Annotated

from typing import Any

import httpx
from fastapi import Depends, FastAPI, Header, Request
from google import genai
from google.genai import types

from app.config import Settings
from app.errors import ApiError
from app.graphs.checkpoint import open_checkpointer
from app.graphs.locks import ThreadLocks
from app.llm.client import LLMClient
from app.llm.embedding import EmbeddingClient
from app.llm.stt import ClovaSpeechClient
from app.nodes.meeting_transcribe import TranscribeLimits
from app.tools.client import SpringToolClient

logger = logging.getLogger(__name__)

# 모델 호출 한 번의 시간 제한(ms). SDK 기본값은 제한이 없어 응답 없는 호출이 Spring의
# 요청을 계속 붙잡는다. SDK는 retry_options를 주지 않으면 재시도하지 않으므로, 이 값이
# 호출 한 번의 대기 한도다. 다시 부르는 것은 LLMClient뿐이다(형식 오류 1회, 도구 선택의
# 429·503은 30초 뒤 요청당 합쳐 1회). 여기에 retry_options를 주면 재시도가 겹치므로 주지 않는다
_GENAI_TIMEOUT_MS = 30_000


def get_settings() -> Settings:
    """환경변수와 .env에서 설정을 읽는다."""
    return Settings()


def require_service_token(
    settings: Annotated[Settings, Depends(get_settings)],
    # Header()는 같은 이름의 요청 헤더를 받는다 (@RequestHeader)
    authorization: Annotated[str | None, Header()] = None,
) -> None:
    """Authorization: Bearer <SPRING_SERVICE_TOKEN>인 요청만 통과시킨다.

    Spring과 AI 서버가 양쪽 방향 호출에 같은 토큰을 쓴다.

    Raises:
        ApiError: 401. 헤더가 없거나 토큰이 다르거나, 서버에 토큰이 설정되지 않음
    """
    expected = settings.spring_service_token
    scheme, _, token = (authorization or "").partition(" ")
    # 서버에 토큰이 없으면 무엇을 보내도 거절한다. 빈 값끼리 같다고 통과시키지 않는다.
    # compare_digest는 걸린 시간으로 토큰을 추측하지 못하게 비교한다. 문자열로 넘기면
    # ASCII가 아닌 글자에서 TypeError가 나므로 bytes로 바꿔 넘긴다
    if (
        expected is None
        or not expected.get_secret_value()
        or scheme != "Bearer"
        or not secrets.compare_digest(
            token.encode("utf-8"), expected.get_secret_value().encode("utf-8")
        )
    ):
        raise ApiError(401, "UNAUTHENTICATED", "인증이 필요합니다.")


# lru_cache: 같은 인자로 다시 부르면 처음 만든 객체를 돌려준다
@lru_cache
def _genai_client(api_key: str) -> genai.Client:
    """키별로 SDK 객체를 한 번만 만든다. 처음 쓸 때 만들어지므로 키가 없어도 서버는 뜬다."""
    return genai.Client(
        api_key=api_key,
        http_options=types.HttpOptions(timeout=_GENAI_TIMEOUT_MS),
    )


# async def라서 이벤트 루프 한 곳에서 실행된다. 동시에 들어온 첫 요청들이 객체를
# 두 번 만드는 일이 없다 (def로 두면 스레드 풀에서 실행된다)
async def get_llm_client(
    settings: Annotated[Settings, Depends(get_settings)],
) -> LLMClient:
    """설정의 키와 모델로 LLMClient를 조립한다.

    Raises:
        ApiError: 503. GEMINI_API_KEY가 없음
    """
    # 키가 없을 때 SDK에 맡기면 다른 환경변수(GOOGLE_API_KEY)를 읽으므로 여기서 막는다
    if settings.gemini_api_key is None or not settings.gemini_api_key.get_secret_value():
        raise ApiError(503, "DEPENDENCY_UNAVAILABLE", "AI 모델을 사용할 수 없습니다.")
    return LLMClient(
        client=_genai_client(settings.gemini_api_key.get_secret_value()),
        model=settings.model_id,
    )


def get_tool_client(
    request: Request,
    settings: Annotated[Settings, Depends(get_settings)],
) -> SpringToolClient:
    """Spring 도구 API 클라이언트를 조립한다.

    HTTP 연결(httpx.AsyncClient)은 요청마다 만들지 않고 앱 시작 때 lifespan이 하나 만들어
    app.state.http_client에 둔다(연결을 재사용한다). 여기서는 가벼운 래퍼만 새로 만든다.

    Raises:
        ApiError: 503. Spring 주소나 서비스 토큰이 설정되지 않았거나 HTTP 클라이언트가 없음
    """
    http = getattr(request.app.state, "http_client", None)
    token = settings.spring_service_token
    if (
        http is None
        or not settings.spring_internal_base_url
        or token is None
        or not token.get_secret_value()
    ):
        raise ApiError(503, "DEPENDENCY_UNAVAILABLE", "Spring 서버를 사용할 수 없습니다.")
    return SpringToolClient(
        http=http,
        base_url=settings.spring_internal_base_url,
        service_token=token.get_secret_value(),
    )


def get_http_client(request: Request) -> httpx.AsyncClient:
    """lifespan이 만든 공용 HTTP 연결을 돌려준다(녹음 내려받기, CLOVA 호출).

    Raises:
        ApiError: 503. 연결이 없음(lifespan 밖에서 불린 경우)
    """
    http = getattr(request.app.state, "http_client", None)
    if http is None:
        raise ApiError(503, "DEPENDENCY_UNAVAILABLE", "외부 서비스를 사용할 수 없습니다.")
    return http


def get_stt_client(
    http: Annotated[httpx.AsyncClient, Depends(get_http_client)],
    settings: Annotated[Settings, Depends(get_settings)],
) -> ClovaSpeechClient:
    """CLOVA Speech 클라이언트를 조립한다.

    Raises:
        ApiError: 503. CLOVA 주소나 키가 설정되지 않음
    """
    secret = settings.clova_speech_secret
    if (
        not settings.clova_speech_invoke_url
        or secret is None
        or not secret.get_secret_value()
    ):
        raise ApiError(503, "DEPENDENCY_UNAVAILABLE", "음성 인식을 사용할 수 없습니다.")
    return ClovaSpeechClient(
        http=http,
        invoke_url=settings.clova_speech_invoke_url,
        secret=secret.get_secret_value(),
    )


async def get_transcribe_gate(
    request: Request,
    settings: Annotated[Settings, Depends(get_settings)],
) -> asyncio.Semaphore:
    """프로세스 공용 전사 동시 처리 세마포어. 처음 부를 때 만든다(async라 이벤트 루프 한 곳)."""
    gate = getattr(request.app.state, "transcribe_gate", None)
    if gate is None:
        gate = asyncio.Semaphore(settings.max_concurrent_transcribe)
        request.app.state.transcribe_gate = gate
    return gate


def get_transcribe_limits(
    settings: Annotated[Settings, Depends(get_settings)],
) -> TranscribeLimits:
    """설정의 녹음 처리 한도를 돌려준다."""
    return TranscribeLimits(
        max_download_bytes=settings.max_download_bytes,
        max_audio_seconds=settings.max_audio_seconds,
        ffmpeg_path=settings.ffmpeg_path,
    )


async def get_embedding_client(
    settings: Annotated[Settings, Depends(get_settings)],
) -> EmbeddingClient:
    """설정의 키와 임베딩 모델로 EmbeddingClient를 조립한다.

    Raises:
        ApiError: 503. GEMINI_API_KEY나 EMBEDDING_MODEL이 없음
    """
    if (
        settings.gemini_api_key is None
        or not settings.gemini_api_key.get_secret_value()
        or not settings.embedding_model
    ):
        raise ApiError(503, "DEPENDENCY_UNAVAILABLE", "임베딩을 사용할 수 없습니다.")
    return EmbeddingClient(
        client=_genai_client(settings.gemini_api_key.get_secret_value()),
        model=settings.embedding_model,
    )


async def try_open_checkpointer(application: FastAPI, database_url: str) -> bool:
    """체크포인터를 열어 application.state에 두고, 성공 여부를 돌려준다. 실패해도 예외를 올리지 않는다.

    lifespan(앱 시작)과 get_checkpointer(재시도)가 함께 쓴다. 연결을 닫을 책임은
    application.state.exit_stack(lifespan이 만든 AsyncExitStack)이 진다. 접속 문자열에는
    비밀번호가 있으므로 실패 로그에는 예외 클래스 이름만 남긴다.
    """
    stack: AsyncExitStack | None = getattr(application.state, "exit_stack", None)
    if stack is None:
        # lifespan 없이 불린 경우(테스트 등). 닫아 줄 곳이 없어 스택만 만들어 둔다
        stack = AsyncExitStack()
        application.state.exit_stack = stack
    try:
        application.state.checkpointer = await stack.enter_async_context(
            open_checkpointer(database_url)
        )
    except Exception as error:
        logger.error("checkpointer_unavailable error=%s", type(error).__name__)
        return False
    return True


async def get_checkpointer(
    request: Request,
    settings: Annotated[Settings, Depends(get_settings)],
) -> Any:
    """앱이 열어 둔 체크포인터(PostgresSaver)를 돌려준다. 없으면 한 번 다시 열어 본다.

    시작 때 DB가 잠깐 불가했어도 앱 재시작 없이 복구되도록, 체크포인터가 없고 DATABASE_URL이
    있으면 잠금 안에서 다시 열기를 시도한다. 잠금은 동시에 온 요청들이 연결을 여러 개
    여는 것을 막는다.

    한계: 이미 열린 연결이 나중에 끊기는 경우는 다루지 않는다(재연결·풀은 이번 범위 밖).

    Raises:
        ApiError: 503. DATABASE_URL이 없거나 다시 열기에 실패함
    """
    application = request.app
    saver = getattr(application.state, "checkpointer", None)
    if saver is not None:
        return saver
    if settings.database_url:
        lock = getattr(application.state, "checkpointer_lock", None)
        if lock is None:
            lock = asyncio.Lock()
            application.state.checkpointer_lock = lock
        async with lock:
            # 잠금을 기다리는 동안 다른 요청이 이미 열었을 수 있다
            saver = getattr(application.state, "checkpointer", None)
            if saver is None and await try_open_checkpointer(application, settings.database_url):
                saver = application.state.checkpointer
    if saver is None:
        raise ApiError(503, "DEPENDENCY_UNAVAILABLE", "데이터베이스를 사용할 수 없습니다.")
    return saver


def get_thread_locks(request: Request) -> ThreadLocks:
    """프로세스 공용 thread 잠금을 돌려준다.

    요청마다 새로 만들면 잠금이 서로 달라 같은 thread의 실행이 겹치므로, lifespan이 만든
    하나를 모든 요청이 공유한다. lifespan이 없는 경우(테스트 등)에는 처음 부를 때 만든다.
    """
    locks = getattr(request.app.state, "thread_locks", None)
    if locks is None:
        locks = ThreadLocks()
        request.app.state.thread_locks = locks
    return locks
