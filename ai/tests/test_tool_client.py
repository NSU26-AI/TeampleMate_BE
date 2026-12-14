"""Spring 도구 클라이언트(SpringToolClient) 테스트. Spring은 httpx.MockTransport로 대신한다.

대상 모듈은 app.tools.client와 app.tools.idempotency다. AI 서버는 업무 데이터를 직접
바꾸지 않고 POST /internal/v1/tools/{name}으로 Spring에 요청한다.
MockTransport는 네트워크 대신 지정한 함수를 호출해 응답을 만든다(Spring의 MockRestServiceServer).

핵심 개념
- Idempotency-Key: 같은 키로 다시 요청하면 Spring이 두 번 처리하지 않는다.
- 결과 불명: 5xx나 연결 끊김은 Spring이 반영했는지 알 수 없다. 쓰기는 같은 키로 한 번 더 보낸다.
- 확정 거절: 첫 시도의 4xx는 반영 안 됨이다. 단, 쓰기의 409 REQUEST_IN_PROGRESS·
  IDEMPOTENCY_KEY_REUSED는 같은 키의 요청이 이미 Spring에 있다는 뜻이라 결과 불명이다.
"""

import json
import uuid
from typing import Any

import httpx
import pytest

_BASE_URL = "http://spring.test:8080"
_TOKEN = "test-service-token"
_RUN_ID = "101"
_ROOM_ID = "7"


class FakeSpring:
    """준비한 응답이나 예외를 순서대로 돌려주고 받은 요청을 기록한다.

    app 코드가 아니라 테스트용 대역이다.
    """

    def __init__(self, *results: httpx.Response | type[httpx.TransportError]) -> None:
        """results의 항목은 돌려줄 응답이거나 던질 예외의 '클래스'다."""
        self._results = list(results)
        self.requests: list[httpx.Request] = []

    def __call__(self, request: httpx.Request) -> httpx.Response:
        """MockTransport가 요청마다 부른다. __call__이 있으면 객체를 함수처럼 호출할 수 있다."""
        self.requests.append(request)
        if not self._results:
            raise AssertionError("준비한 응답보다 많이 호출했습니다")
        result = self._results.pop(0)
        if isinstance(result, httpx.Response):
            return result
        raise result("연결 실패", request=request)

    @property
    def keys(self) -> list[str]:
        """요청별 Idempotency-Key. 재시도가 같은 키를 썼는지 비교할 때 쓴다."""
        return [request.headers["Idempotency-Key"] for request in self.requests]

    @property
    def bodies(self) -> list[Any]:
        """요청별 본문을 JSON으로 읽은 값."""
        return [json.loads(request.content) for request in self.requests]


def _ok(body: Any = None) -> httpx.Response:
    """200 성공 응답. body를 생략하면 임의의 성공 본문을 쓴다."""
    return httpx.Response(200, json={"ok": True} if body is None else body)


def _error(status: int, code: str, field_errors: list | None = None) -> httpx.Response:
    """openapi의 Error 스키마를 따르는 오류 응답."""
    return httpx.Response(
        status,
        json={
            "code": code,
            "message": f"{code} 안내",
            "requestId": "req-1",
            "fieldErrors": field_errors or [],
        },
    )


def _not_json(status: int) -> httpx.Response:
    """프록시의 HTML 오류 페이지처럼 JSON이 아닌 응답."""
    return httpx.Response(status, text="<html>Bad Gateway</html>")


async def _call(
    spring: FakeSpring,
    name: str = "send_message",
    payload: dict[str, Any] | None = None,
    *,
    run_id: str = _RUN_ID,
    room_id: str = _ROOM_ID,
    step: int = 1,
    is_write: bool = True,
) -> Any:
    """FakeSpring에 연결한 클라이언트로 call_tool을 한 번 부른다.

    `*` 뒤의 인자는 이름을 적어야만 넘길 수 있다. async with는 끝나면 HTTP 클라이언트를
    닫는다(Java의 try-with-resources).
    """
    from app.tools.client import SpringToolClient

    async with httpx.AsyncClient(transport=httpx.MockTransport(spring)) as http:
        client = SpringToolClient(http=http, base_url=_BASE_URL, service_token=_TOKEN)
        return await client.call_tool(
            name,
            {"memberId": "3"} if payload is None else payload,
            run_id=run_id,
            room_id=room_id,
            step=step,
            is_write=is_write,
        )


# --- 멱등키 ---


def test_멱등키는_run과_step이_같으면_같은_UUIDv5다() -> None:
    """키는 run_id + step 순번으로 결정적으로 만든다. 재개로 노드가 다시 실행돼도 같은 키다.

    UUIDv5는 입력이 같으면 항상 같은 값이 나오는 UUID다(무작위인 v4와 다르다).
    막는 사고: 재개할 때 새 키가 만들어져 메시지가 두 번 발송되는 것.
    """
    from app.tools.idempotency import make_idempotency_key

    key = make_idempotency_key(_RUN_ID, 1)

    assert key == make_idempotency_key(_RUN_ID, 1)
    assert isinstance(key, str)
    assert uuid.UUID(key).version == 5


def test_멱등키는_run이나_step이_다르면_다르다() -> None:
    """다른 실행이나 다른 순번의 호출은 다른 키를 쓴다. 이어 붙인 글자가 같아도 구분한다.

    ("1", 11)과 ("11", 1)은 구분자 없이 이으면 둘 다 "111"이 된다.
    막는 사고: 서로 다른 호출이 같은 키가 되어 뒤의 호출이 무시되거나 409가 나는 것.
    """
    from app.tools.idempotency import make_idempotency_key

    keys = [
        make_idempotency_key(run_id, step)
        for run_id, step in [("1", 1), ("1", 2), ("2", 1), ("1", 11), ("11", 1)]
    ]

    assert len(set(keys)) == len(keys)


# --- 정상 ---


@pytest.mark.parametrize(
    ("name", "is_write"), [("send_message", True), ("get_room_status", False)]
)
async def test_도구_호출은_계약의_경로와_헤더와_본문으로_보낸다(
    name: str, is_write: bool
) -> None:
    """POST /internal/v1/tools/{name}, serviceBearer, Idempotency-Key(조회 도구도 필수), runId·roomId 본문.

    `[request] = spring.requests`는 요청이 정확히 1개일 때만 통과한다.
    막는 사고: 경로·인증·헤더·본문이 내부 API 계약과 달라 Spring이 거절하는 것.
    """
    from app.tools.idempotency import make_idempotency_key

    spring = FakeSpring(_ok())

    await _call(spring, name, {"memberId": "3"}, step=2, is_write=is_write)

    [request] = spring.requests
    assert request.method == "POST"
    assert str(request.url) == f"{_BASE_URL}/internal/v1/tools/{name}"
    assert request.headers["Authorization"] == f"Bearer {_TOKEN}"
    assert request.headers["Idempotency-Key"] == make_idempotency_key(_RUN_ID, 2)
    assert request.headers["Content-Type"] == "application/json"
    assert spring.bodies == [{"memberId": "3", "runId": _RUN_ID, "roomId": _ROOM_ID}]


@pytest.mark.parametrize("body", [{"messageId": "55"}, [{"memberId": "3"}]])
async def test_성공_응답의_JSON을_그대로_돌려준다(body: Any) -> None:
    """성공 응답은 공통 data 봉투 없이 리소스를 그대로 돌려준다.

    막는 사고: 객체든 목록이든 클라이언트가 모양을 바꿔 모델이 잘못된 값을 보는 것.
    """
    spring = FakeSpring(_ok(body))

    assert await _call(spring) == body


async def test_도구_인자는_runId와_roomId를_덮어쓰지_못한다() -> None:
    """LLM이 만든 인자에 runId·roomId가 있어도 실행 컨텍스트의 값을 보낸다.

    막는 사고: 모델이 지어낸 roomId로 다른 방의 데이터를 읽거나 바꾸는 것.
    """
    spring = FakeSpring(_ok())

    await _call(spring, payload={"runId": "999", "roomId": "888", "memberId": "3"})

    assert spring.bodies == [{"memberId": "3", "runId": _RUN_ID, "roomId": _ROOM_ID}]


async def test_같은_run과_step으로_다시_호출하면_같은_키와_본문을_보낸다() -> None:
    """같은 키 재호출. interrupt 후 재실행돼도 Spring이 중복 효과를 막을 수 있어야 한다.

    막는 사고: 같은 키인데 본문이 달라 409 IDEMPOTENCY_KEY_REUSED가 나거나, 키가 달라 중복 반영되는 것.
    """
    spring = FakeSpring(_ok(), _ok())

    await _call(spring, step=3)
    await _call(spring, step=3)

    assert spring.keys[0] == spring.keys[1]
    assert spring.requests[0].content == spring.requests[1].content


async def test_step이_다르면_다른_키를_보낸다() -> None:
    """한 실행 안의 서로 다른 호출은 서로 다른 키를 쓴다.

    막는 사고: 한 실행의 두 번째 메시지가 첫 번째의 재전송으로 취급되어 사라지는 것.
    """
    spring = FakeSpring(_ok(), _ok())

    await _call(spring, step=1)
    await _call(spring, step=2)

    assert spring.keys[0] != spring.keys[1]


# --- 거절(4xx): 결과가 확정이므로 재시도하지 않는다 ---


@pytest.mark.parametrize("is_write", [True, False])
@pytest.mark.parametrize(
    ("status", "code"),
    [
        (429, "FOLLOWUP_LIMIT"),
        (429, "TOOL_BUDGET_EXCEEDED"),
        (409, "VERSION_CONFLICT"),
        (404, "NOT_FOUND"),
    ],
)
async def test_4xx는_ToolError로_알리고_재시도하지_않는다(
    status: int, code: str, is_write: bool
) -> None:
    """하루 1회 팔로업 초과, 도구 한도 초과, 버전 충돌 등의 거절은 코드 그대로 전달하고 1번만 호출한다.

    막는 사고: Spring이 규칙으로 거절한 요청을 다시 보내거나, 거절 코드를 잃어 그래프가
    대응하지 못하는 것.
    """
    from app.tools.client import ToolError

    spring = FakeSpring(_error(status, code))

    with pytest.raises(ToolError) as caught:
        await _call(spring, is_write=is_write)

    error = caught.value
    assert error.status_code == status
    assert error.code == code
    assert error.message == f"{code} 안내"
    assert error.request_id == "req-1"
    assert error.field_errors == []
    assert len(spring.requests) == 1


async def test_ToolError는_fieldErrors를_담는다() -> None:
    """규칙 거절의 필드 오류를 잃지 않는다.

    막는 사고: 어느 값이 왜 거절됐는지 정보가 사라지는 것.
    """
    from app.tools.client import ToolError

    field_errors = [{"field": "text", "reason": "팀원 이름을 넣을 수 없습니다"}]
    spring = FakeSpring(_error(422, "VALIDATION_ERROR", field_errors))

    with pytest.raises(ToolError) as caught:
        await _call(spring)

    assert caught.value.field_errors == field_errors


@pytest.mark.parametrize(
    "response",
    [
        _not_json(403),
        httpx.Response(401),
        httpx.Response(422, json={"detail": "형식이 다른 오류"}),
        httpx.Response(400, json=["형식이 다른 오류"]),
        httpx.Response(400, json={"code": 123}),
    ],
    ids=["JSON_아님", "본문_없음", "code_없음", "객체_아님", "code가_문자열_아님"],
)
async def test_공통_형식이_아닌_오류는_UNKNOWN_ERROR다(response: httpx.Response) -> None:
    """오류 코드가 공통 형식이 아니면 UNKNOWN_ERROR로 알리고 상태 코드는 유지한다.

    막는 사고: 예상 밖의 오류 본문 때문에 클라이언트가 파싱 예외로 죽는 것.
    """
    from app.tools.client import ToolError

    spring = FakeSpring(response)

    with pytest.raises(ToolError) as caught:
        await _call(spring)

    assert caught.value.code == "UNKNOWN_ERROR"
    assert caught.value.status_code == response.status_code
    assert len(spring.requests) == 1


# --- 멱등키 관련 409: 쓰기는 결과 불명, 읽기는 거절 ---

_IDEMPOTENCY_CONFLICTS = ["REQUEST_IN_PROGRESS", "IDEMPOTENCY_KEY_REUSED"]


@pytest.mark.parametrize("code", _IDEMPOTENCY_CONFLICTS)
async def test_쓰기의_첫_시도가_멱등키_409면_재시도_없이_결과_불명이다(code: str) -> None:
    """두 코드는 같은 키의 요청이 Spring에 이미 있다는 뜻이라 반영됐을 수 있다.

    막는 사고: '반영 안 됨'으로 알려 모델이 새 키로 같은 메시지를 또 보내는 것.
    """
    from app.tools.client import ToolResultUnknownError

    spring = FakeSpring(_error(409, code))

    with pytest.raises(ToolResultUnknownError):
        await _call(spring)

    assert len(spring.requests) == 1


@pytest.mark.parametrize("code", _IDEMPOTENCY_CONFLICTS)
async def test_읽기의_멱등키_409는_ToolError다(code: str) -> None:
    """조회는 데이터를 바꾸지 않으므로 반영 여부를 따지지 않는다.

    막는 사고: 읽기 거절 때문에 실행 전체가 끝나는 것.
    """
    from app.tools.client import ToolError

    spring = FakeSpring(_error(409, code))

    with pytest.raises(ToolError) as caught:
        await _call(spring, "get_room_status", {}, is_write=False)

    assert caught.value.code == code
    assert len(spring.requests) == 1


# --- 쓰기의 결과 불명: 같은 키·본문으로 총 2번 ---

# '반영됐는지 알 수 없는' 결과의 종류. 실행마다 새 객체를 쓰도록 lambda(이름 없는 함수)로
# 감쌌다. pytest.param의 id는 테스트 이름에 붙는 표시다.
_UNKNOWN_RESULTS = [
    pytest.param(lambda: _error(500, "INTERNAL_ERROR"), id="500"),
    pytest.param(lambda: _error(503, "SERVICE_UNAVAILABLE"), id="503"),
    pytest.param(lambda: _not_json(502), id="502_HTML"),
    pytest.param(lambda: httpx.ConnectError, id="ConnectError"),
    pytest.param(lambda: httpx.ReadTimeout, id="ReadTimeout"),
    pytest.param(lambda: _not_json(200), id="JSON_아닌_200"),
    pytest.param(lambda: httpx.Response(200), id="본문_없는_200"),
]


@pytest.mark.parametrize("make_result", _UNKNOWN_RESULTS)
async def test_쓰기의_결과가_계속_불명이면_같은_키로_2번_호출하고_알린다(
    make_result: Any,
) -> None:
    """5xx, 전송 오류, JSON이 아닌 2xx는 같은 키·같은 본문으로 총 2번 호출 후 ToolResultUnknownError.

    막는 사고: 반영됐을 수 있는 쓰기를 실패로 단정해 모델이 새 키로 또 시도하는 것.
    """
    from app.tools.client import ToolResultUnknownError

    spring = FakeSpring(make_result(), make_result())

    with pytest.raises(ToolResultUnknownError):
        await _call(spring)

    assert len(spring.requests) == 2
    assert spring.keys[0] == spring.keys[1]
    assert spring.requests[0].content == spring.requests[1].content


@pytest.mark.parametrize("make_result", _UNKNOWN_RESULTS)
async def test_쓰기의_첫_결과가_불명이어도_재시도가_성공하면_결과를_돌려준다(
    make_result: Any,
) -> None:
    """재시도 1회에서 확정 응답을 받으면 성공이다.

    막는 사고: 잠깐의 장애 때문에 실행 전체가 실패하는 것.
    """
    spring = FakeSpring(make_result(), _ok({"messageId": "55"}))

    result = await _call(spring)

    assert result == {"messageId": "55"}
    assert len(spring.requests) == 2
    assert spring.keys[0] == spring.keys[1]
    assert spring.requests[0].content == spring.requests[1].content


# --- 읽기의 실패: 재시도하지 않는다 ---


@pytest.mark.parametrize(
    "result",
    [_error(500, "INTERNAL_ERROR"), httpx.ConnectError],
    ids=["500", "ConnectError"],
)
async def test_읽기의_500과_연결_실패는_재시도_없이_ToolError다(
    result: httpx.Response | type[httpx.TransportError],
) -> None:
    """조회 도구는 결과 불명 처리를 하지 않고 1번만 호출한다.

    조회는 데이터를 바꾸지 않아 '반영 여부'를 따질 필요가 없다.
    막는 사고: 읽기 실패를 결과 불명으로 처리해 실행이 불필요하게 종료되는 것.
    """
    from app.tools.client import ToolError

    spring = FakeSpring(result)

    with pytest.raises(ToolError):
        await _call(spring, "get_room_status", {}, is_write=False)

    assert len(spring.requests) == 1


# --- 결정 (a): 첫 호출이 불명이면 재시도의 4xx도 확정으로 보지 않는다 ---


@pytest.mark.parametrize("make_result", _UNKNOWN_RESULTS)
@pytest.mark.parametrize(
    ("status", "code"),
    [(409, "IDEMPOTENCY_KEY_REUSED"), (429, "TOOL_BUDGET_EXCEEDED")],
)
async def test_쓰기의_첫_결과가_불명이고_재시도가_4xx면_결과_불명이다(
    make_result: Any, status: int, code: str
) -> None:
    """첫 호출이 반영됐을 수 있으므로 재시도의 거절을 '반영 안 됨'으로 알리지 않는다.

    막는 사고: 첫 요청이 처리됐는데 재시도가 거절된 것을 보고 "반영 안 됨"으로 알려
    같은 일을 다시 하는 것.
    """
    from app.tools.client import ToolResultUnknownError

    spring = FakeSpring(make_result(), _error(status, code))

    with pytest.raises(ToolResultUnknownError):
        await _call(spring)

    assert len(spring.requests) == 2
    assert spring.keys[0] == spring.keys[1]


# --- 결정 (b): 읽기의 전송 오류와 JSON 아닌 2xx ---


@pytest.mark.parametrize(
    "transport_error", [httpx.ConnectError, httpx.ReadTimeout]
)
async def test_읽기의_전송_오류는_status_0의_UNKNOWN_ERROR다(
    transport_error: type[httpx.TransportError],
) -> None:
    """HTTP 응답이 없으면 status_code는 0이고 1번만 호출한다.

    막는 사고: httpx 예외가 그대로 새어 나가 그래프의 도구 오류 처리를 벗어나는 것.
    """
    from app.tools.client import ToolError

    spring = FakeSpring(transport_error)

    with pytest.raises(ToolError) as caught:
        await _call(spring, "get_room_status", {}, is_write=False)

    assert caught.value.status_code == 0
    assert caught.value.code == "UNKNOWN_ERROR"
    assert caught.value.field_errors == []
    assert len(spring.requests) == 1


@pytest.mark.parametrize(
    "response",
    [_not_json(200), httpx.Response(200)],
    ids=["JSON_아님", "본문_없음"],
)
async def test_읽기의_JSON_아닌_2xx는_UNKNOWN_ERROR다(response: httpx.Response) -> None:
    """읽을 수 없는 성공 응답은 ToolError로 알리고 1번만 호출한다.

    막는 사고: 읽지 못한 응답을 빈 결과로 여겨 모델이 '데이터 없음'으로 판단하는 것.
    """
    from app.tools.client import ToolError

    spring = FakeSpring(response)

    with pytest.raises(ToolError) as caught:
        await _call(spring, "get_room_status", {}, is_write=False)

    assert caught.value.code == "UNKNOWN_ERROR"
    assert caught.value.status_code == 200
    assert len(spring.requests) == 1


# --- 예외 메시지에는 요청 본문과 토큰을 넣지 않는다 ---


@pytest.mark.parametrize(
    ("results", "is_write"),
    [
        ((_error(422, "VALIDATION_ERROR"),), True),
        ((httpx.ConnectError, httpx.ConnectError), True),
        ((httpx.ConnectError,), False),
        ((_not_json(200),), False),
    ],
    ids=["4xx", "결과_불명", "읽기_전송_오류", "읽기_JSON_아님"],
)
async def test_예외_메시지에_요청_본문과_토큰이_없다(
    results: tuple[Any, ...], is_write: bool
) -> None:
    """예외는 로그에 남을 수 있다.

    막는 사고: 로그를 통해 메시지 본문과 서비스 토큰이 새는 것.
    """
    from app.tools.client import ToolError, ToolResultUnknownError

    with pytest.raises((ToolError, ToolResultUnknownError)) as caught:
        await _call(FakeSpring(*results), payload={"text": "비밀-본문"}, is_write=is_write)

    shown = f"{caught.value} {caught.value!r}"
    assert "비밀-본문" not in shown
    assert _TOKEN not in shown


@pytest.mark.parametrize("suffix", ["/", "//"], ids=["한_개", "두_개"])
async def test_base_url_끝의_슬래시는_제거한다(suffix: str) -> None:
    """설정값 끝에 '/'가 있어도 경로에 '//'가 생기지 않는다.

    막는 사고: 환경변수 표기 차이 때문에 경로가 '//internal'이 되어 404가 나는 것.
    """
    from app.tools.client import SpringToolClient

    spring = FakeSpring(_ok())
    async with httpx.AsyncClient(transport=httpx.MockTransport(spring)) as http:
        client = SpringToolClient(
            http=http, base_url=_BASE_URL + suffix, service_token=_TOKEN
        )
        await client.call_tool(
            "get_workload", {}, run_id=_RUN_ID, room_id=_ROOM_ID, step=1, is_write=False
        )

    assert str(spring.requests[0].url) == f"{_BASE_URL}/internal/v1/tools/get_workload"


# --- post: 도구 API 밖의 내부 API(A106~A108)도 같은 규칙으로 부른다 (#51) ---

_POST_PATH = "/internal/v1/rule-proposals"


async def _post(spring: FakeSpring, *, is_write: bool = True, payload: dict[str, Any] | None = None) -> Any:
    """FakeSpring에 연결한 클라이언트로 post를 한 번 부른다."""
    from app.tools.client import SpringToolClient

    async with httpx.AsyncClient(transport=httpx.MockTransport(spring)) as http:
        client = SpringToolClient(http=http, base_url=_BASE_URL, service_token=_TOKEN)
        return await client.post(
            _POST_PATH,
            {"text": "규칙"} if payload is None else payload,
            run_id=_RUN_ID,
            room_id=_ROOM_ID,
            key="101:1:draft",
            is_write=is_write,
        )


async def test_post는_준_경로와_키로_보내고_runId_roomId를_실행_값으로_채운다() -> None:
    """경로와 Idempotency-Key는 호출한 쪽이 정하고, 방·실행은 컨텍스트 값이 우선한다."""
    spring = FakeSpring(_ok({"id": "9"}))

    result = await _post(spring, payload={"runId": "999", "roomId": "888", "text": "규칙"})

    assert result == {"id": "9"}
    [request] = spring.requests
    assert request.method == "POST"
    assert str(request.url) == f"{_BASE_URL}{_POST_PATH}"
    assert request.headers["Authorization"] == f"Bearer {_TOKEN}"
    assert spring.keys == ["101:1:draft"]
    assert spring.bodies == [{"text": "규칙", "runId": _RUN_ID, "roomId": _ROOM_ID}]


async def test_post의_쓰기는_결과가_불명이면_같은_키로_2번_보내고_알린다() -> None:
    """call_tool과 같은 재시도 규칙이다."""
    from app.tools.client import ToolResultUnknownError

    spring = FakeSpring(_error(500, "INTERNAL_ERROR"), _error(500, "INTERNAL_ERROR"))

    with pytest.raises(ToolResultUnknownError):
        await _post(spring)

    assert spring.keys == ["101:1:draft", "101:1:draft"]
    assert spring.requests[0].content == spring.requests[1].content


async def test_post의_읽기는_재시도하지_않는다() -> None:
    """is_write=False면 5xx도 한 번만 보내고 ToolError다."""
    from app.tools.client import ToolError

    spring = FakeSpring(_error(500, "INTERNAL_ERROR"))

    with pytest.raises(ToolError):
        await _post(spring, is_write=False)

    assert len(spring.requests) == 1


async def test_post의_4xx는_재시도_없이_ToolError다() -> None:
    """거절 코드는 그대로 전달한다."""
    from app.tools.client import ToolError

    spring = FakeSpring(_error(409, "INVALID_STATE"))

    with pytest.raises(ToolError) as caught:
        await _post(spring)

    assert caught.value.code == "INVALID_STATE"
    assert len(spring.requests) == 1
