"""ThreadLocks(app.graphs.locks) 테스트: 같은 thread는 직렬, 다른 thread는 병렬.

ai.md 4절: "같은 thread는 직렬로 실행한다." 막는 사고: 같은 방의 두 실행이 동시에
체크포인트를 읽고 써서 step과 멱등키가 겹치는 것.
"""

import asyncio

from app.graphs.locks import ThreadLocks


class _Probe:
    """guard 안에서 동시에 몇 개가 실행 중인지 센다."""

    def __init__(self) -> None:
        self.running = 0
        self.max_running = 0

    async def work(self, locks: ThreadLocks, thread_id: str) -> None:
        async with locks.guard(thread_id):
            self.running += 1
            self.max_running = max(self.max_running, self.running)
            await asyncio.sleep(0.05)
            self.running -= 1


async def test_같은_thread는_동시에_들어가지_않는다() -> None:
    """같은 thread_id로 guard를 동시에 잡으면 한 번에 하나만 실행한다."""
    locks, probe = ThreadLocks(), _Probe()

    await asyncio.gather(*(probe.work(locks, "room:7") for _ in range(3)))

    assert probe.max_running == 1


async def test_다른_thread는_동시에_실행한다() -> None:
    """다른 thread_id는 서로 기다리지 않는다."""
    locks, probe = ThreadLocks(), _Probe()

    await asyncio.gather(probe.work(locks, "room:7"), probe.work(locks, "room:8"))

    assert probe.max_running == 2


async def test_예외가_나도_잠금을_풀어_다음_실행이_진행한다() -> None:
    """guard 안에서 예외가 나도 잠금이 풀린다. 막는 사고: 한 번 실패한 방이 영원히 멈추는 것."""
    locks = ThreadLocks()

    try:
        async with locks.guard("room:7"):
            raise RuntimeError("실패")
    except RuntimeError:
        pass

    async with asyncio.timeout(1):
        async with locks.guard("room:7"):
            pass
