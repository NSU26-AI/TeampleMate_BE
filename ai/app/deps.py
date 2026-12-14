"""FastAPI Depends로 주입하는 것들 (설정, 서비스 인증, LLM·Spring 클라이언트, 체크포인터, 잠금).

app/main.py의 엔드포인트가 Depends(...)로 받는다. Spring의 빈 주입에 해당하고, 테스트는
app.dependency_overrides로 이 함수들을 바꿔 끼운다.

앱 수명 동안 하나만 있어야 하는 것(HTTP 연결, 체크포인터 연결, thread 잠금)은 main.py의
lifespan이 app.state에 두고, 여기 함수는 request.app.state에서 꺼내 준다.
"""

import secrets
from functools import lru_cache
from typing import Annotated

from typing import Any

from fastapi import Depends, Header, Request
from google import genai
from google.genai import types

from app.config import Settings
from app.errors import ApiError
from app.graphs.locks import ThreadLocks
from app.llm.client import LLMClient
from app.tools.client import SpringToolClient

# 모델 호출 한 번의 시간 제한(ms). SDK 기본값은 제한이 없어 응답 없는 호출이 Spring의
# 요청을 계속 붙잡는다. SDK는 retry_options를 주지 않으면 재시도하지 않으므로, 이 값이
# 호출 한 번의 대기 한도다 (LLMClient의 형식 오류 재시도까지 하면 최대 두 번)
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


def get_checkpointer(request: Request) -> Any:
    """앱 시작 때 연 체크포인터(PostgresSaver)를 돌려준다.

    DB에 접속하지 못했거나 DATABASE_URL이 없으면 lifespan이 None으로 두므로, 서버는 뜨되
    이 의존성을 쓰는 요청만 503이 된다. 상태를 저장하지 못하는 채로 실행하지 않기 위해서다.

    Raises:
        ApiError: 503. 체크포인터가 열려 있지 않음
    """
    saver = getattr(request.app.state, "checkpointer", None)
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
