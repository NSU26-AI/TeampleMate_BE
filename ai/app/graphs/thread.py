"""thread_id 규칙. thread는 방 단위이고 1:1 대화는 분리한다.

thread_id는 LangGraph가 "어느 대화의 상태인지" 구분하는 저장 키다.
키가 섞이면 다른 방의 기억이나 1:1 고충 내용이 팀 대화에 새어 나갈 수 있어,
문자열을 직접 조립하지 말고 아래 함수를 쓴다 (ai.md 4절).

    room:7                 7번 방의 팀 대화
    room:7:private:12      7번 방에서 12번 팀원과의 1:1 대화
    room:7:private:12:complaint:5
                           12번 팀원의 5번 고충을 처리하는 실행(고충마다 따로 둔다)
"""

import re

# 문자열로 직렬화한 BIGINT ID. fullmatch로 끝의 개행까지 거절한다
# 정규식 뜻: 1~9로 시작하고 뒤에 숫자 0개 이상 (0, 007, -1은 안 됨)
_ID_PATTERN = re.compile(r"[1-9][0-9]*")


def _require_id(value: str, label: str) -> str:
    """ID 형식이면 그대로 돌려주고, 아니면 ValueError를 낸다. label은 오류 메시지용 이름."""
    if not _ID_PATTERN.fullmatch(value):
        raise ValueError(f"{label}가 올바른 ID가 아닙니다")
    return value


def room_thread_id(room_id: str) -> str:
    """방 thread_id: room:{id}"""
    return f"room:{_require_id(room_id, 'room_id')}"


def private_thread_id(room_id: str, member_id: str) -> str:
    """1:1 대화 thread_id: room:{id}:private:{memberId}"""
    member = _require_id(member_id, "member_id")
    return f"{room_thread_id(room_id)}:private:{member}"


def complaint_thread_id(room_id: str, member_id: str, complaint_id: str) -> str:
    """고충 처리 실행의 thread_id: room:{id}:private:{memberId}:complaint:{complaintId}

    고충 실행은 제보자 승인을 기다리며 멈춰 있을 수 있다. 같은 제보자의 다른 고충이 그
    체크포인트를 덮어쓰지 않도록 고충마다 thread를 나눈다. ID 형식이 아니면 ValueError다.
    """
    complaint = _require_id(complaint_id, "complaint_id")
    return f"{private_thread_id(room_id, member_id)}:complaint:{complaint}"


def belongs_to_room(thread_id: str, room_id: str) -> bool:
    """thread_id가 그 방의 thread(방, 1:1, 고충)인지 본다. room_id가 잘못되면 ValueError다.

    start_run이 실행을 시작하기 전에 확인한다.
    """
    room_thread = room_thread_id(room_id)
    if thread_id == room_thread:
        return True
    # 앞부분만 비교하면 "room:1"이 "room:12"도 통과시키므로 ":private:"까지 붙여 비교한다
    prefix = f"{room_thread}:private:"
    if not thread_id.startswith(prefix):
        return False
    # thread_id[len(prefix):]는 앞부분을 잘라낸 나머지. "12" 또는 "12:complaint:5" 모양이다.
    # split(":")이 1조각이면 1:1, 3조각이고 가운데가 complaint면 고충 thread다
    parts = thread_id[len(prefix) :].split(":")
    if len(parts) == 3 and parts[1] == "complaint":
        parts = [parts[0], parts[2]]
    elif len(parts) != 1:
        return False
    return all(_ID_PATTERN.fullmatch(part) for part in parts)
