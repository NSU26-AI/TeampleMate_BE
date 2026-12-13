"""thread_id 규칙 테스트. thread_id는 방 단위이고 1:1 대화는 분리한다.

대상 모듈은 app.graphs.thread다. thread_id는 LangGraph가 저장 상태(체크포인트)를
구분하는 키다(세션 ID와 비슷). 키가 섞이면 다른 방이나 1:1 대화의 내용이 이어진다.

@pytest.mark.parametrize는 값 목록만큼 테스트를 반복한다(JUnit의 @ParameterizedTest).
"""

import pytest

# `[1-9][0-9]*` 전체 일치(fullmatch)에 맞지 않는 값. 끝의 개행과 구분자 끼워 넣기도 거절해야 한다
_BAD_IDS = [
    "",
    "0",
    "01",
    "-1",
    "1.5",
    "abc",
    " 1",
    "1 ",
    "1\n",
    "１",
    "1:private:2",
]


def test_방_thread_id_형식() -> None:
    """방 thread_id는 room:{id}다.

    막는 사고: 형식이 바뀌어 이미 저장된 체크포인트를 찾지 못하는 것.
    """
    from app.graphs.thread import room_thread_id

    assert room_thread_id("7") == "room:7"
    assert room_thread_id("1234567890123") == "room:1234567890123"


def test_1대1_thread_id_형식() -> None:
    """1:1 대화 thread_id는 room:{id}:private:{memberId}다.

    막는 사고: 1:1 대화가 방 thread와 같은 키를 써서 비공개 내용이 섞이는 것.
    """
    from app.graphs.thread import private_thread_id

    assert private_thread_id("7", "30") == "room:7:private:30"


@pytest.mark.parametrize("bad", _BAD_IDS)
def test_방_thread_id는_잘못된_ID를_거절한다(bad: str) -> None:
    """ID가 양의 정수 문자열이 아니면 ValueError다.

    pytest.raises는 블록 안에서 그 예외가 나야 통과한다(assertThrows).
    막는 사고: 검증 없는 문자열로 같은 방이 두 키("1"과 "01")를 갖거나 다른 형식의 키가 생기는 것.
    """
    from app.graphs.thread import room_thread_id

    with pytest.raises(ValueError):
        room_thread_id(bad)


@pytest.mark.parametrize("bad", _BAD_IDS)
def test_1대1_thread_id는_잘못된_ID를_거절한다(bad: str) -> None:
    """방 ID와 팀원 ID 어느 쪽이 잘못돼도 ValueError다.

    막는 사고: ID에 ":private:" 같은 구분자를 끼워 넣어 다른 사람의 1:1 thread를 가리키는 것.
    """
    from app.graphs.thread import private_thread_id

    with pytest.raises(ValueError):
        private_thread_id(bad, "3")
    with pytest.raises(ValueError):
        private_thread_id("7", bad)
