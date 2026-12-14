"""앱 lifespan(시작·종료)과 실제 deps 함수의 분기 테스트.

`with TestClient(app)`으로 열면 lifespan이 실제로 실행된다. open_checkpointer는 가짜로
바꿔 DB에 접속하지 않는다(app.deps.open_checkpointer를 monkeypatch).
막는 사고: DB 장애 때 서버가 못 뜨는 것, 접속 문자열이 로그에 남는 것, 종료 때 연결이 안 닫히는 것,
시작 때 한 번 실패한 체크포인터가 영원히 복구되지 않는 것.
"""

import logging
from contextlib import asynccontextmanager
from typing import Any

import pytest
from fastapi.testclient import TestClient

_URL = "postgresql://user:비밀번호-문자열@db:5432/x"


class _Saver:
    """체크포인터 대역. 닫혔는지 기록한다."""

    closed = False


def _fake_open(saver: _Saver, failures: list[Exception] | None = None) -> Any:
    """open_checkpointer 대역. failures에 든 예외를 하나씩 던지고 다 쓰면 saver를 연다."""
    pending = list(failures or [])

    @asynccontextmanager
    async def _open(database_url: str) -> Any:
        _open.calls += 1  # type: ignore[attr-defined]
        if pending:
            raise pending.pop(0)
        try:
            yield saver
        finally:
            saver.closed = True

    _open.calls = 0  # type: ignore[attr-defined]
    return _open


def _app() -> Any:
    from app.main import app

    return app


def test_DATABASE_URL이_없으면_뜨고_체크포인터가_없다() -> None:
    app = _app()
    with TestClient(app) as client:
        assert client.get("/health").status_code == 200
        assert not hasattr(app.state, "checkpointer")
        assert hasattr(app.state, "http_client")
    assert not hasattr(app.state, "http_client")


def test_접속_실패여도_뜨고_로그에는_클래스_이름만(
    monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    caplog.set_level(logging.DEBUG)
    monkeypatch.setenv("DATABASE_URL", _URL)
    monkeypatch.setattr(
        "app.deps.open_checkpointer",
        _fake_open(_Saver(), [ConnectionError(_URL)]),
    )
    app = _app()
    with TestClient(app) as client:
        assert client.get("/health").status_code == 200
        assert not hasattr(app.state, "checkpointer")
    assert "ConnectionError" in caplog.text
    assert "비밀번호-문자열" not in caplog.text


def test_종료하면_http_client와_체크포인터가_닫힌다(monkeypatch: pytest.MonkeyPatch) -> None:
    saver = _Saver()
    monkeypatch.setenv("DATABASE_URL", _URL)
    monkeypatch.setattr("app.deps.open_checkpointer", _fake_open(saver))
    app = _app()
    with TestClient(app):
        http = app.state.http_client
        assert app.state.checkpointer is saver
        assert not http.is_closed
    assert saver.closed
    assert http.is_closed


def test_시작_때_실패해도_첫_요청에서_다시_열어_복구한다(monkeypatch: pytest.MonkeyPatch) -> None:
    """처음 실패 → get_checkpointer가 재시도해 성공. 성공한 뒤에는 다시 열지 않는다."""
    saver = _Saver()
    monkeypatch.setenv("DATABASE_URL", _URL)
    fake = _fake_open(saver, [ConnectionError("x")])
    monkeypatch.setattr("app.deps.open_checkpointer", fake)
    app = _app()

    import asyncio

    from fastapi import Request

    from app.config import Settings
    from app.deps import get_checkpointer

    with TestClient(app):
        assert not hasattr(app.state, "checkpointer")
        request = Request({"type": "http", "app": app, "headers": []})
        settings = Settings(database_url=_URL)
        first = asyncio.run(get_checkpointer(request, settings))
        assert first is saver
        assert asyncio.run(get_checkpointer(request, settings)) is saver
        # 시작 때 1회 실패 + 재연결 1회. 성공한 뒤에는 다시 열지 않는다
        assert fake.calls == 2
    # 재연결로 열린 체크포인터도 앱 종료 때 닫힌다
    assert saver.closed


def test_다시_열기도_실패하면_503(monkeypatch: pytest.MonkeyPatch) -> None:
    import asyncio

    from fastapi import Request

    from app.config import Settings
    from app.errors import ApiError
    from app.deps import get_checkpointer

    monkeypatch.setattr(
        "app.deps.open_checkpointer",
        _fake_open(_Saver(), [ConnectionError("x"), ConnectionError("y")]),
    )
    app = _app()
    with TestClient(app):
        request = Request({"type": "http", "app": app, "headers": []})
        with pytest.raises(ApiError) as caught:
            asyncio.run(get_checkpointer(request, Settings(database_url=_URL)))
        assert caught.value.status == 503


def test_주소와_토큰이_없으면_get_tool_client가_503이다() -> None:
    from fastapi import Request

    from app.config import Settings
    from app.deps import get_tool_client
    from app.errors import ApiError

    app = _app()
    with TestClient(app):
        request = Request({"type": "http", "app": app, "headers": []})
        with pytest.raises(ApiError) as caught:
            get_tool_client(request, Settings())
        assert caught.value.status == 503
        client = get_tool_client(
            request,
            Settings(spring_internal_base_url="http://spring", spring_service_token="t"),
        )
        assert client is not None


def test_lifespan_없이도_get_thread_locks가_공용_잠금을_돌려준다() -> None:
    from fastapi import FastAPI, Request

    from app.deps import get_thread_locks

    bare = FastAPI()
    request = Request({"type": "http", "app": bare, "headers": []})
    first = get_thread_locks(request)
    assert first is get_thread_locks(request)
    assert bare.state.thread_locks is first


def test_동시_요청이_와도_체크포인터는_한_번만_열린다(monkeypatch: pytest.MonkeyPatch) -> None:
    import asyncio

    from fastapi import Request

    from app.config import Settings
    from app.deps import get_checkpointer

    saver = _Saver()
    fake = _fake_open(saver)
    monkeypatch.setattr("app.deps.open_checkpointer", fake)
    app = _app()
    with TestClient(app):
        request = Request({"type": "http", "app": app, "headers": []})
        settings = Settings(database_url=_URL)

        async def both() -> list[Any]:
            return list(
                await asyncio.gather(
                    get_checkpointer(request, settings), get_checkpointer(request, settings)
                )
            )

        results = asyncio.run(both())
        assert results == [saver, saver]
        assert fake.calls == 1
