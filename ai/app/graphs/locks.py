"""thread별 직렬 실행 잠금 (ai.md 4절: 같은 thread는 직렬로 실행한다).

막으려는 사고: 같은 방의 두 실행이 동시에 체크포인트를 읽고 써서 step 번호와
멱등키가 겹치는 것. 다른 방(thread)의 실행은 서로 기다리지 않는다.

주의: 이 잠금은 서버 프로세스 하나 안에서만 유효하다(V1은 AI 서버 1대).
"""

import asyncio
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager


class ThreadLocks:
    """thread_id마다 asyncio.Lock 하나를 두는 보관소."""

    def __init__(self) -> None:
        # thread_id -> Lock. 방 수만큼만 생기므로 지우지 않는다
        self._locks: dict[str, asyncio.Lock] = {}

    @asynccontextmanager
    async def guard(self, thread_id: str) -> AsyncIterator[None]:
        """`async with locks.guard(id):` 블록 안을 thread당 한 번에 하나만 실행한다.

        @asynccontextmanager는 yield 앞을 "들어갈 때", 뒤를 "나올 때"로 쓰는 문법이다
        (Java의 try-with-resources와 비슷). async with 블록에서 예외가 나도 풀린다.
        """
        # 이벤트 루프는 한 스레드라 await 없이 setdefault까지 끝나므로 Lock이 둘 생기지 않는다
        lock = self._locks.setdefault(thread_id, asyncio.Lock())
        async with lock:
            yield
