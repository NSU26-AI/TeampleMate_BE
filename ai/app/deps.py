"""FastAPI Depends로 주입하는 것들 (설정, 서비스 인증, LLM 클라이언트).

app/main.py의 엔드포인트가 Depends(...)로 받는다. Spring의 빈 주입에 해당하고, 테스트는
app.dependency_overrides로 get_settings와 get_llm_client를 바꿔 끼운다.
"""

import secrets
from functools import lru_cache
from typing import Annotated

from fastapi import Depends, Header
from google import genai
from google.genai import types

from app.config import Settings
from app.errors import ApiError
from app.llm.client import LLMClient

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
