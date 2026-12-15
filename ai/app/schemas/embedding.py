"""임베딩 API(POST /internal/v1/embeddings)의 요청·응답 스키마 (이슈 #81, 회의 기억 검색용).

임베딩은 글을 숫자 벡터로 바꾼 것이다. 저장과 검색(pgvector, room_id 필터)은 Spring이 하고,
AI 서버는 벡터만 만들어 돌려준다. model을 함께 돌려주는 이유는 모델이나 차원이 바뀌면
Spring이 전체를 다시 색인해야 하기 때문이다(ai.md 8절).
"""

from typing import Annotated

from pydantic import AfterValidator, BaseModel, ConfigDict, Field

# 한 번에 보낼 수 있는 글 수. Gemini의 한 요청 상한(100)에 맞춘 값이다
MAX_EMBED_TEXTS = 100


def _not_blank(value: str) -> str:
    """공백만 있는 글을 거절한다. 받은 값은 메시지에 넣지 않는다."""
    if not value.strip():
        raise ValueError("빈 글은 받을 수 없습니다")
    return value


class EmbeddingRequest(BaseModel):
    """임베딩 요청. 결과 벡터의 순서는 texts의 순서와 같다."""

    model_config = ConfigDict(extra="forbid", serialize_by_alias=True)

    texts: list[Annotated[str, AfterValidator(_not_blank)]] = Field(
        min_length=1, max_length=MAX_EMBED_TEXTS
    )


class EmbeddingResponse(BaseModel):
    """임베딩 결과."""

    model_config = ConfigDict(extra="forbid", serialize_by_alias=True)

    model: str
    vectors: list[list[float]]
