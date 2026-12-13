"""쓰기 도구의 멱등키.

"멱등"은 같은 요청을 여러 번 보내도 한 번 보낸 것과 결과가 같다는 뜻이다.
Spring은 Idempotency-Key 헤더가 같으면 두 번 반영하지 않는다.

그래서 키를 난수로 만들면 안 된다. 재시도나 재개 때 다른 키가 나오기 때문이다.
run_id(어느 실행)와 step(몇 번째 호출)으로 **계산해서** 만든다.
SpringToolClient.call_tool이 이 함수를 쓴다.
"""

import uuid

# UUIDv5는 "이름공간 + 문자열"을 해시해 UUID를 만든다. 입력이 같으면 결과가 항상 같다
# 값을 바꾸면 재개 때 다른 키가 나와 중복 효과가 생길 수 있다
_NAMESPACE = uuid.uuid5(uuid.NAMESPACE_URL, "teamplemate:tool-call")


def make_idempotency_key(run_id: str, step: int) -> str:
    """run_id와 step 순번이 같으면 항상 같은 키를 만든다."""
    return str(uuid.uuid5(_NAMESPACE, f"{run_id}:{step}"))
