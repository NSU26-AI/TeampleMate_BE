"""LangGraph 체크포인트(PostgresSaver) 설정 테스트.

실제 PostgreSQL에는 연결하지 않는다. psycopg의 연결 함수를 Fake로 바꾸고
AsyncPostgresSaver.setup()은 호출 사실만 기록한다.

대상 모듈은 app.graphs.checkpoint다.
- 체크포인트: 에이전트 실행 상태의 저장본. 업무 DB와 같은 PostgreSQL의 langgraph 스키마에 둔다.
- psycopg: Python의 PostgreSQL 드라이버(JDBC에 해당). conninfo는 접속 문자열이다.
- search_path: 스키마 이름을 생략한 SQL이 어느 스키마를 쓸지 정하는 PostgreSQL 설정.
- setup(): LangGraph가 자기 테이블을 만드는 메서드. 스키마는 만들어 주지 않는다.

가짜 객체 관계: _FakeDatabase(기록장) <- 가짜_db 픽스처 -> _FakeConnection -> _FakeCursor/_FakeTransaction
"""

import traceback
from typing import Any
from urllib.parse import quote

import pytest
from langgraph.checkpoint.postgres.aio import AsyncPostgresSaver
from psycopg import AsyncConnection, Connection
from psycopg.conninfo import conninfo_to_dict
from psycopg.rows import dict_row

_URL = "postgresql://teamplemate:test-db-password@db.internal:5433/teamplemate"
# setup()보다 먼저 실행해야 하는 SQL(소문자·공백 정리 후 비교)
_SCHEMA_SQL = "create schema if not exists langgraph"


def _search_path(options: str) -> str | None:
    """libpq options 문자열에서 실제로 적용되는 search_path를 찾는다(뒤의 값이 이긴다)."""
    # 1) 공백으로 나누되 역슬래시로 이스케이프한 공백은 값의 일부로 둔다
    tokens: list[str] = []
    current = ""
    escaped = False
    for char in options:
        if escaped:
            current += char
            escaped = False
        elif char == "\\":
            escaped = True
        elif char.isspace():
            if current:
                tokens.append(current)
            current = ""
        else:
            current += char
    if current:
        tokens.append(current)

    # 2) '-c name=value', '-cname=value', '--name=value' 세 가지 표기를 읽는다
    result = None
    index = 0
    while index < len(tokens):
        token = tokens[index]
        setting = ""
        if token == "-c" and index + 1 < len(tokens):
            index += 1
            setting = tokens[index]
        elif token.startswith(("-c", "--")):
            setting = token[2:]
        name, separator, value = setting.partition("=")
        if separator and name.lower().replace("-", "_") == "search_path":
            result = value
        index += 1
    return result


# 아래 가짜 객체의 __aenter__/__aexit__는 async with 블록의 시작과 끝에 불린다
class _FakeCursor:
    """SQL 실행 커서 대역(JDBC의 Statement). 실행한 SQL을 연결에 알린다."""
    def __init__(self, conn: "_FakeConnection") -> None:
        self._conn = conn

    async def __aenter__(self) -> "_FakeCursor":
        return self

    async def __aexit__(self, *exc: object) -> None:
        return None

    async def execute(self, query: Any, params: Any = None, **kwargs: Any) -> "_FakeCursor":
        self._conn.record(query)
        return self


class _FakeTransaction:
    """conn.transaction() 블록 대역. 예외 없이 벗어나면 커밋한다(@Transactional과 비슷)."""
    def __init__(self, conn: "_FakeConnection") -> None:
        self._conn = conn

    async def __aenter__(self) -> "_FakeTransaction":
        self._conn.in_transaction = True
        return self

    async def __aexit__(self, exc_type: object, *exc: object) -> None:
        self._conn.in_transaction = False
        if exc_type is None:
            await self._conn.commit()


# psycopg의 AsyncConnection 대역
class _FakeConnection:
    """실행한 SQL이 언제 확정(커밋)되는지까지 흉내 내는 연결."""

    def __init__(self, log: list[str], conninfo: str, kwargs: dict[str, Any]) -> None:
        self.log = log
        self.conninfo = conninfo
        self.kwargs = kwargs
        self.autocommit = bool(kwargs.get("autocommit", False))
        self.in_transaction = False
        self.closed = False
        self._pending_schema = False

    def record(self, query: Any) -> None:
        """스키마 생성 SQL만 추적한다. autocommit이 아니면 commit 전까지 '대기' 상태다."""
        text = query if isinstance(query, str) else query.as_string(None)
        if " ".join(text.split()).rstrip(";").strip().lower() != _SCHEMA_SQL:
            return
        self._pending_schema = True
        if self.autocommit and not self.in_transaction:
            self._flush()

    def _flush(self) -> None:
        """대기 중인 스키마 생성을 확정하고 순서 기록(log)에 남긴다."""
        if self._pending_schema:
            self._pending_schema = False
            self.log.append("schema_committed")

    async def execute(self, query: Any, params: Any = None, **kwargs: Any) -> _FakeCursor:
        self.record(query)
        return _FakeCursor(self)

    def cursor(self, *args: Any, **kwargs: Any) -> _FakeCursor:
        return _FakeCursor(self)

    def transaction(self, *args: Any, **kwargs: Any) -> _FakeTransaction:
        return _FakeTransaction(self)

    async def set_autocommit(self, value: bool) -> None:
        self.autocommit = value

    async def commit(self) -> None:
        self._flush()

    async def rollback(self) -> None:
        self._pending_schema = False

    async def close(self) -> None:
        # 커밋하지 않고 닫으면 변경은 사라진다
        self.closed = True

    async def __aenter__(self) -> "_FakeConnection":
        return self

    async def __aexit__(self, exc_type: object, *exc: object) -> None:
        if exc_type is None:
            await self.commit()
        await self.close()


class _FakeDatabase:
    """테스트가 들여다보는 기록. log는 일어난 순서, connections는 열린 연결,
    setup_savers는 setup()을 부른 객체, setup_error를 넣으면 setup()이 실패한다.
    """
    def __init__(self) -> None:
        self.log: list[str] = []
        self.connections: list[_FakeConnection] = []
        self.setup_savers: list[AsyncPostgresSaver] = []
        self.setup_error: Exception | None = None


# monkeypatch.setattr로 라이브러리의 메서드를 테스트 동안만 바꿔 끼운다
@pytest.fixture
def 가짜_db(monkeypatch: pytest.MonkeyPatch) -> _FakeDatabase:
    """psycopg 연결과 setup()을 Fake로 바꾼다."""
    db = _FakeDatabase()

    async def connect(conninfo: str = "", **kwargs: Any) -> _FakeConnection:
        conn = _FakeConnection(db.log, conninfo, kwargs)
        db.connections.append(conn)
        return conn

    def sync_connect(*args: Any, **kwargs: Any) -> None:
        raise AssertionError("비동기 컨텍스트에서 동기 연결을 열면 안 된다")

    async def setup(saver: AsyncPostgresSaver) -> None:
        db.log.append("setup")
        db.setup_savers.append(saver)
        if db.setup_error is not None:
            raise db.setup_error

    monkeypatch.setattr(AsyncConnection, "connect", connect)
    monkeypatch.setattr(Connection, "connect", sync_connect)
    monkeypatch.setattr(AsyncPostgresSaver, "setup", setup)
    return db


def test_conninfo에_search_path가_langgraph로_들어간다() -> None:
    """체크포인터 연결의 search_path는 langgraph 스키마다.

    막는 사고: 체크포인트 테이블이 public 스키마에 생겨 Flyway가 관리하는 업무 테이블과 섞이는 것.
    """
    from app.graphs.checkpoint import build_checkpoint_conninfo

    params = conninfo_to_dict(build_checkpoint_conninfo(_URL))

    assert _search_path(params.get("options", "")) == "langgraph"


def test_conninfo는_URL의_접속_정보를_보존한다() -> None:
    """postgresql:// URL의 호스트, 포트, 사용자, 비밀번호, DB 이름은 바뀌지 않는다.

    막는 사고: search_path를 더하다가 접속 대상이 바뀌는 것.
    """
    from app.graphs.checkpoint import build_checkpoint_conninfo

    params = conninfo_to_dict(build_checkpoint_conninfo(_URL))

    assert params["host"] == "db.internal"
    assert str(params["port"]) == "5433"
    assert params["user"] == "teamplemate"
    assert params["password"] == "test-db-password"
    assert params["dbname"] == "teamplemate"


@pytest.mark.parametrize(
    "password",
    [
        "p@ss:w/rd",
        "a?b#c&d=e",
        "100%25+plus",
        "with space",
        "quote'and\\backslash",
        "비밀번호",
    ],
)
def test_conninfo는_비밀번호의_특수문자를_보존한다(password: str) -> None:
    """퍼센트 인코딩된 특수문자 비밀번호는 conninfo에서도 같은 값이다.

    quote는 URL의 퍼센트 인코딩이다.
    막는 사고: 문자열을 직접 이어 붙여 특수문자 비밀번호일 때만 접속에 실패하는 것.
    """
    from app.graphs.checkpoint import build_checkpoint_conninfo

    url = f"postgresql://teamplemate:{quote(password, safe='')}@localhost:5432/teamplemate"

    params = conninfo_to_dict(build_checkpoint_conninfo(url))

    assert params["password"] == password
    assert params["host"] == "localhost"
    assert params["dbname"] == "teamplemate"
    assert _search_path(params.get("options", "")) == "langgraph"


def test_conninfo는_기존_options와_다른_매개변수를_보존한다() -> None:
    """URL에 이미 options가 있으면 지우지 않고 search_path를 더한다.

    막는 사고: 운영에서 준 SSL이나 타임아웃 설정이 사라지는 것.
    """
    from app.graphs.checkpoint import build_checkpoint_conninfo

    url = f"{_URL}?sslmode=require&options=-c%20statement_timeout%3D5000"

    params = conninfo_to_dict(build_checkpoint_conninfo(url))

    assert "-c statement_timeout=5000" in params["options"]
    assert _search_path(params["options"]) == "langgraph"
    assert params["sslmode"] == "require"
    assert params["password"] == "test-db-password"


def test_conninfo는_기존_search_path보다_langgraph가_우선한다() -> None:
    """options에 다른 search_path가 있어도 적용되는 값은 langgraph다.

    막는 사고: URL에 있던 search_path 때문에 테이블이 다른 스키마에 생기는 것.
    """
    from app.graphs.checkpoint import build_checkpoint_conninfo

    url = f"{_URL}?options=-c%20search_path%3Dpublic"

    params = conninfo_to_dict(build_checkpoint_conninfo(url))

    assert _search_path(params.get("options", "")) == "langgraph"


async def test_스키마를_먼저_만들고_setup을_호출한다(가짜_db: _FakeDatabase) -> None:
    """CREATE SCHEMA IF NOT EXISTS langgraph가 확정된 뒤에 setup()을 한 번 호출한다.

    인자 가짜_db는 위의 픽스처가 넣어 준다.
    막는 사고: 빈 DB에서 첫 기동이 실패하거나, 커밋되지 않은 스키마 생성이 사라지는 것.
    """
    from app.graphs.checkpoint import open_checkpointer

    async with open_checkpointer(_URL):
        # 컨텍스트 본문에 들어왔을 때는 준비가 끝나 있어야 한다
        assert 가짜_db.log == ["schema_committed", "setup"]


async def test_setup이_끝난_saver를_돌려준다(가짜_db: _FakeDatabase) -> None:
    """돌려주는 체크포인터는 setup()을 마친 AsyncPostgresSaver이고, 연결이 열려 있다.

    async with는 블록을 벗어날 때 자원을 정리한다(try-with-resources).
    막는 사고: 준비가 안 됐거나 이미 닫힌 체크포인터를 그래프에 넘기는 것.
    """
    from app.graphs.checkpoint import open_checkpointer

    async with open_checkpointer(_URL) as saver:
        assert isinstance(saver, AsyncPostgresSaver)
        assert 가짜_db.setup_savers == [saver]
        assert not saver.conn.closed


async def test_saver의_연결은_langgraph_스키마를_쓴다(가짜_db: _FakeDatabase) -> None:
    """체크포인트 테이블이 langgraph 스키마에 생기도록 saver의 연결에 search_path를 준다.

    막는 사고: 스키마만 만들고 실제 연결은 public을 쓰거나, 연결 옵션이 빠져 setup()이나
    저장·조회가 실제 DB에서 실패하는 것.
    """
    from app.graphs.checkpoint import open_checkpointer

    async with open_checkpointer(_URL) as saver:
        conn = saver.conn
        params = conninfo_to_dict(conn.conninfo)

        assert _search_path(params.get("options", "")) == "langgraph"
        assert params["password"] == "test-db-password"
        # setup()의 CREATE INDEX CONCURRENTLY와 행 조회에 필요한 연결 설정
        assert conn.autocommit is True
        assert conn.kwargs.get("row_factory") is dict_row


async def test_컨텍스트를_벗어나면_연결을_닫는다(가짜_db: _FakeDatabase) -> None:
    """async with를 벗어나면 연 연결을 모두 닫는다.

    막는 사고: DB 연결 누수.
    """
    from app.graphs.checkpoint import open_checkpointer

    async with open_checkpointer(_URL):
        pass

    assert 가짜_db.connections
    assert all(conn.closed for conn in 가짜_db.connections)


async def test_setup이_실패하면_예외를_알리고_연결을_닫는다(
    가짜_db: _FakeDatabase,
) -> None:
    """setup() 실패는 삼키지 않고, 본문을 실행하지 않으며 연결을 남기지 않는다.

    막는 사고: 준비에 실패했는데 서버가 정상처럼 계속 돌거나 연결이 남는 것.
    """
    from app.graphs.checkpoint import open_checkpointer

    가짜_db.setup_error = RuntimeError("setup 실패")
    entered = False

    with pytest.raises(RuntimeError, match="setup 실패"):
        async with open_checkpointer(_URL):
            entered = True

    assert not entered
    assert 가짜_db.connections
    assert all(conn.closed for conn in 가짜_db.connections)


@pytest.mark.parametrize(
    "url",
    [
        "postgresql+psycopg://teamplemate:test-db-password@db.internal/teamplemate",
        f"{_URL}?bad=1",
        "postgresql://teamplemate:test-db-password%zz@db.internal/teamplemate",
    ],
)
def test_잘못된_URL의_오류에는_접속_문자열이_없다(url: str) -> None:
    """파싱에 실패해도 예외 메시지와 traceback에 접속 정보가 남지 않는다.

    막는 사고: 설정 오타 하나로 DB 비밀번호가 기동 로그에 찍히는 것.
    """
    from app.graphs.checkpoint import build_checkpoint_conninfo

    with pytest.raises(ValueError) as caught:
        build_checkpoint_conninfo(url)

    text = "".join(traceback.format_exception(caught.value))
    assert "test-db-password" not in text
    assert "db.internal" not in str(caught.value)


def test_UTF8이_아닌_퍼센트_인코딩의_오류에는_접속_정보가_없다() -> None:
    """%ff가 든 비밀번호의 디코딩 오류는 원문 바이트를 담고 있어 그대로 올리지 않는다.

    __suppress_context__는 `raise ... from None`으로 원래 예외를 traceback에서 숨겼다는 표시다.
    막는 사고: 디코딩 예외 객체를 통해 비밀번호가 새는 것.
    """
    from app.graphs.checkpoint import build_checkpoint_conninfo

    url = "postgresql://teamplemate:test-db-password%ff@db.internal/teamplemate"

    with pytest.raises(ValueError) as caught:
        build_checkpoint_conninfo(url)

    # UnicodeDecodeError도 ValueError지만 object 속성에 비밀번호가 남는다
    assert type(caught.value) is ValueError
    assert caught.value.__cause__ is None
    assert caught.value.__suppress_context__
    text = "".join(traceback.format_exception(caught.value))
    for leaked in ("test-db-password", "db.internal"):
        assert leaked not in text
        assert leaked not in repr(caught.value)
