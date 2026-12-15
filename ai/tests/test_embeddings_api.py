"""임베딩 API(POST /internal/v1/embeddings) 테스트 (이슈 #81). Gemini는 가짜로 대신한다."""

from collections.abc import Iterator
from types import SimpleNamespace
from typing import Any

import pytest
from fastapi.testclient import TestClient

_PATH = "/internal/v1/embeddings"
_TOKEN = "test-service-token"
_AUTH = {"Authorization": f"Bearer {_TOKEN}"}


class _FakeModels:
    """SDK의 client.aio.models.embed_content 대역."""

    def __init__(self, vectors: list[list[float]] | Exception) -> None:
        self._vectors = vectors
        self.calls: list[dict[str, Any]] = []

    async def embed_content(self, *, model: str, contents: Any, config: Any = None) -> Any:
        self.calls.append({"model": model, "contents": contents})
        if isinstance(self._vectors, Exception):
            raise self._vectors
        return SimpleNamespace(
            embeddings=[SimpleNamespace(values=v) for v in self._vectors]
        )


class _FakeGenai:
    def __init__(self, vectors: list[list[float]] | Exception) -> None:
        self.models = _FakeModels(vectors)
        self.aio = SimpleNamespace(models=self.models)


@pytest.fixture
def overrides() -> Iterator[dict[Any, Any]]:
    from app.main import app

    yield app.dependency_overrides
    app.dependency_overrides.clear()


def _client(overrides: dict[Any, Any], fake: _FakeGenai, model: str = "emb-test") -> TestClient:
    from app.config import Settings
    from app.deps import get_embedding_client, get_settings
    from app.llm.embedding import EmbeddingClient
    from app.main import app

    settings = Settings(spring_service_token=_TOKEN)
    overrides[get_settings] = lambda: settings
    overrides[get_embedding_client] = lambda: EmbeddingClient(client=fake, model=model)
    return TestClient(app)


def test_글_순서대로_벡터와_모델을_돌려준다(overrides: dict[Any, Any]) -> None:
    fake = _FakeGenai([[0.1, 0.2], [0.3, 0.4]])

    response = _client(overrides, fake).post(_PATH, json={"texts": ["가", "나"]}, headers=_AUTH)

    assert response.status_code == 200
    assert response.json() == {"model": "emb-test", "vectors": [[0.1, 0.2], [0.3, 0.4]]}
    assert fake.models.calls == [{"model": "emb-test", "contents": ["가", "나"]}]


def test_벡터_개수가_글_개수와_다르면_503(overrides: dict[Any, Any]) -> None:
    fake = _FakeGenai([[0.1]])

    response = _client(overrides, fake).post(_PATH, json={"texts": ["가", "나"]}, headers=_AUTH)

    assert response.status_code == 503
    assert response.json()["code"] == "DEPENDENCY_UNAVAILABLE"


def test_모델_호출_실패는_503이고_원문을_싣지_않는다(overrides: dict[Any, Any]) -> None:
    fake = _FakeGenai(RuntimeError("비밀 원문 가"))

    response = _client(overrides, fake).post(_PATH, json={"texts": ["가"]}, headers=_AUTH)

    assert response.status_code == 503
    assert "비밀 원문" not in response.text


@pytest.mark.parametrize("texts", [[], [" "], ["가"] * 101])
def test_잘못된_글_목록은_400(overrides: dict[Any, Any], texts: list[str]) -> None:
    response = _client(overrides, _FakeGenai([])).post(_PATH, json={"texts": texts}, headers=_AUTH)

    assert response.status_code == 400


def test_토큰이_없으면_401(overrides: dict[Any, Any]) -> None:
    response = _client(overrides, _FakeGenai([[0.1]])).post(_PATH, json={"texts": ["가"]})

    assert response.status_code == 401


def test_임베딩_모델이_설정되지_않으면_503(overrides: dict[Any, Any]) -> None:
    """EMBEDDING_MODEL이 없으면(A·B 합의 전) 기본 모델을 지어내지 않고 503이다."""
    from app.config import Settings
    from app.deps import get_settings
    from app.main import app

    settings = Settings(spring_service_token=_TOKEN, gemini_api_key="k")
    overrides[get_settings] = lambda: settings

    response = TestClient(app).post(_PATH, json={"texts": ["가"]}, headers=_AUTH)

    assert response.status_code == 503
