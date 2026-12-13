"""LangGraph 체크포인트(PostgresSaver) 설정.

업무 데이터와 같은 PostgreSQL의 langgraph 스키마에 저장한다. 체크포인터 테이블은
Flyway 마이그레이션이 아니라 AsyncPostgresSaver.setup()이 만든다. 따라서 Flyway
파일에 체크포인터 테이블을 넣지 않는다.

접속 문자열에는 비밀번호가 있으므로 로그와 예외 메시지에 넣지 않는다.

── 용어 ──
체크포인트: 그래프 실행 상태의 저장본. 서버가 재시작해도 이어 갈 수 있게 한다.
스키마: DB 안의 폴더 같은 것. 업무 테이블과 섞이지 않게 langgraph에 따로 둔다.
search_path: 테이블 이름만 썼을 때 어느 스키마에서 찾을지 정하는 PostgreSQL 설정.

아직 부르는 곳이 없다. 앱 시작 때 open_checkpointer를 열어 그래프에 넘기게 된다.
"""

from collections.abc import AsyncIterator
from contextlib import asynccontextmanager

from langgraph.checkpoint.postgres.aio import AsyncPostgresSaver
from psycopg import ProgrammingError
from psycopg.conninfo import conninfo_to_dict, make_conninfo

_SCHEMA = "langgraph"


def build_checkpoint_conninfo(database_url: str) -> str:
    """접속 정보에 search_path=langgraph를 더한 conninfo를 만든다.

    conninfo는 PostgreSQL 드라이버(psycopg)가 읽는 접속 문자열이다.

    Raises:
        ValueError: database_url을 해석할 수 없음 (메시지에 원문을 넣지 않는다)
    """
    try:
        params = conninfo_to_dict(database_url)  # 문자열 → 항목별 딕셔너리
    except (ProgrammingError, UnicodeError):
        # 오류 메시지와 디코딩 오류의 바이트에는 접속 문자열이 들어 있어 원인을 잇지 않는다
        raise ValueError("database_url 형식이 올바르지 않습니다") from None

    # 뒤에 온 설정이 이기므로 기존 options 뒤에 붙인다
    options = f"{params.get('options', '')} -c search_path={_SCHEMA}".strip()
    return make_conninfo(database_url, options=options)


# @asynccontextmanager: `async with open_checkpointer(url) as saver:` 형태로 쓰게 해 준다
# Java의 try-with-resources처럼 블록을 벗어나면 자동으로 정리된다
@asynccontextmanager
async def open_checkpointer(database_url: str) -> AsyncIterator[AsyncPostgresSaver]:
    """스키마와 테이블을 준비한 체크포인터를 연다. 벗어나면 연결을 닫는다.

    지금은 연결 1개를 쓴다. 앱에 붙일 때 연결 풀을 쓸지 정해야 한다.
    """
    conninfo = build_checkpoint_conninfo(database_url)
    async with AsyncPostgresSaver.from_conn_string(conninfo) as saver:
        # setup()은 스키마를 만들지 않으므로 먼저 만든다
        await saver.conn.execute(f"CREATE SCHEMA IF NOT EXISTS {_SCHEMA}")
        await saver.setup()  # 체크포인트 테이블 생성 (이미 있으면 그대로 둔다)
        yield saver  # 여기서 saver를 빌려주고, with 블록이 끝나면 돌아와 연결을 닫는다
