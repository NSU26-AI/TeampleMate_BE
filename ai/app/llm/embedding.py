"""Gemini 임베딩 클라이언트 (이슈 #81, 회의 기억 검색용).

글 목록을 벡터 목록으로 바꾼다. 저장과 검색은 Spring(pgvector)이 한다.
모델 이름은 설정(EMBEDDING_MODEL)으로 받는다. 회의 기억 검색에는 gemini-embedding-001을 사용한다.
입력 글은 로그와 예외 메시지에 넣지 않는다.
"""

from google import genai


class EmbeddingFailedError(Exception):
    """임베딩 응답이 요청과 맞지 않는다(개수 불일치, 벡터 없음). 내용은 담지 않는다."""


class EmbeddingClient:
    """Gemini embed_content 호출. SDK 객체는 밖에서 받는다(테스트는 가짜를 넣는다)."""

    def __init__(self, *, client: genai.Client, model: str) -> None:
        self._client = client
        self._model = model

    @property
    def model(self) -> str:
        """응답에 함께 돌려줄 모델 이름."""
        return self._model

    async def embed(self, texts: list[str]) -> list[list[float]]:
        """texts와 같은 순서·개수의 벡터를 돌려준다. 통신 오류는 SDK 예외 그대로 올린다.

        Raises:
            EmbeddingFailedError: 응답의 벡터 개수가 글 개수와 다르거나 비어 있음
        """
        response = await self._client.aio.models.embed_content(
            model=self._model, contents=texts
        )
        embeddings = response.embeddings or []
        vectors = [list(item.values or []) for item in embeddings]
        if len(vectors) != len(texts) or any(not vector for vector in vectors):
            raise EmbeddingFailedError
        return vectors
