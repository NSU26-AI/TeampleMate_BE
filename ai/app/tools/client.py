"""Spring 도구 API(/internal/v1/tools/*) 클라이언트.

AI 서버는 DB를 직접 바꾸지 않는다. 데이터를 읽거나 바꾸려면 전부 여기서 Spring을 부른다.
Spring의 RestClient/FeignClient에 해당하는 파일이다.

가장 신경 쓴 것은 **중복 쓰기 방지**다. 쓰기 요청을 보냈는데 답을 못 받으면
"실패한 것"인지 "성공했는데 답만 못 받은 것"인지 알 수 없다. 이때:

    1. 같은 Idempotency-Key, 같은 본문으로 한 번 더 보낸다
       (Spring은 같은 키를 두 번 반영하지 않으므로 안전하다)
    2. 그래도 모르면 ToolResultUnknownError → 그래프가 실행을 끝낸다

조회는 데이터를 바꾸지 않아 반영 여부를 따질 필요가 없으므로, 여기서는 재시도하지 않고
ToolError를 낸다.

예외: 쓰기의 첫 시도에 409 REQUEST_IN_PROGRESS·IDEMPOTENCY_KEY_REUSED가 오면 같은 키의
요청이 Spring에 이미 있다는 뜻이다. 반영됐을 수 있으므로 재시도 없이
ToolResultUnknownError를 낸다.
"""

from typing import Any

import httpx

from app.tools.idempotency import make_idempotency_key

# Spring의 공통 오류 형식으로 읽을 수 없을 때 AI 서버가 붙이는 코드
_UNKNOWN_CODE = "UNKNOWN_ERROR"

# 409 중 '같은 Idempotency-Key의 요청이 이미 있다'는 코드 (API 명세 1절)
_IDEMPOTENCY_CONFLICT_CODES = {"REQUEST_IN_PROGRESS", "IDEMPOTENCY_KEY_REUSED"}


class ToolError(Exception):
    """도구 호출 실패. HTTP 응답을 받지 못했으면 status_code는 0이다.

    "반영되지 않았다고 볼 수 있는" 실패다. 그래프는 code와 message를 AI에게 알려 준다.
    """

    def __init__(
        self,
        status_code: int,
        code: str,  # 예: FOLLOWUP_LIMIT, VERSION_CONFLICT (API 명세 1절)
        message: str,
        request_id: str | None = None,  # Spring 로그에서 찾을 때 쓰는 번호
        field_errors: list[dict[str, str]] | None = None,  # 어느 필드가 틀렸는지
    ) -> None:
        # 예외 메시지에는 상태와 코드만 넣는다. 본문·토큰은 넣지 않는다
        super().__init__(f"{status_code} {code}")
        self.status_code = status_code
        self.code = code
        self.message = message
        self.request_id = request_id
        self.field_errors = field_errors or []  # None이면 빈 목록


class ToolResultUnknownError(Exception):
    """쓰기가 Spring에 반영됐는지 알 수 없다."""


class SpringToolClient:
    """도구 이름과 인자를 받아 Spring 도구 API를 호출한다."""

    def __init__(
        self, *, http: httpx.AsyncClient, base_url: str, service_token: str
    ) -> None:
        """
        Args:
            http: HTTP 클라이언트(주입). 테스트는 가짜 응답을 주는 클라이언트를 넣는다
            base_url: Spring 주소. /internal/v1은 빼고 넘긴다
            service_token: AI 서버가 Spring에 자신을 증명하는 토큰
        """
        self._http = http
        # 끝의 /를 떼어 주소에 //가 생기지 않게 한다
        self._base_url = base_url.rstrip("/")
        self._service_token = service_token

    async def call_tool(
        self,
        name: str,
        payload: dict[str, Any],
        *,
        run_id: str,
        room_id: str,
        step: int,
        is_write: bool,
    ) -> Any:
        """도구를 호출해 응답 JSON을 돌려준다.

        쓰기의 결과가 불명이면 같은 키·본문으로 한 번 더 호출한다.

        Args:
            name: 도구 이름 (URL의 마지막 부분)
            payload: 도구 인자
            run_id, room_id: 어느 실행, 어느 방인지
            step: 이번 실행의 몇 번째 도구 호출인지 (멱등키 재료)
            is_write: 데이터를 바꾸는 호출인지

        Raises:
            ToolError: 거절됨(4xx), 또는 조회 실패
            ToolResultUnknownError: 쓰기가 반영됐는지 알 수 없음(멱등키 409 포함)
        """
        url = f"{self._base_url}/internal/v1/tools/{name}"  # f"..."는 문자열 안에 변수 삽입
        headers = {
            "Authorization": f"Bearer {self._service_token}",
            # 명세상 조회 도구도 이 헤더가 필수다
            "Idempotency-Key": make_idempotency_key(run_id, step),
        }
        # 실행 컨텍스트의 값이 도구 인자보다 우선한다
        # ({**a, ...}는 a를 복사한 뒤 뒤의 값으로 덮어쓴다. AI가 다른 방 ID를 넣어도 무시된다)
        body = {**payload, "runId": run_id, "roomId": room_id}

        attempts = 2 if is_write else 1
        for attempt in range(attempts):  # attempt는 0, 1
            # 성공하면 return, 첫 시도의 4xx면 raise로 빠져나간다.
            # 그 밖에는 마지막 실패가 failure에 남은 채 다음 시도나 반복문 뒤로 간다
            try:
                response = await self._http.post(url, headers=headers, json=body)
            except httpx.RequestError:
                # 연결 끊김, 시간 초과 등. Spring이 받았는지조차 알 수 없다
                failure = ToolError(0, _UNKNOWN_CODE, "Spring 서버와 통신하지 못했습니다")
                continue

            if response.is_success:  # 2xx
                try:
                    return response.json()
                except ValueError:
                    # 성공 상태인데 본문을 못 읽음 → 반영은 됐을 수 있다
                    failure = ToolError(
                        response.status_code,
                        _UNKNOWN_CODE,
                        "Spring 응답을 읽지 못했습니다",
                    )
                    continue

            # 여기부터는 2xx가 아닌 응답
            failure = _to_tool_error(response)
            # 쓰기의 멱등키 409는 4xx여도 반영됐을 수 있다. 다시 보내지 않고 끝낸다
            if is_write and failure.code in _IDEMPOTENCY_CONFLICT_CODES:
                break
            # 첫 시도의 4xx만 '반영되지 않음'이 확정이다.
            # 재시도의 4xx는 첫 호출이 반영됐을 수 있어 불명으로 남긴다.
            if response.is_client_error:  # 4xx
                if attempt == 0:
                    raise failure
                break
            # 5xx는 반복문이 계속 돌아 (쓰기라면) 한 번 더 보낸다

        if is_write:
            raise ToolResultUnknownError(
                f"도구 {name}의 반영 여부를 알 수 없습니다"
            ) from failure  # from은 원인 예외를 연결한다 (Java의 cause)
        raise failure


def _to_tool_error(response: httpx.Response) -> ToolError:
    """공통 오류 형식을 ToolError로 옮긴다. 형식이 다르면 UNKNOWN_ERROR다.

    공통 형식: {"code", "message", "requestId", "fieldErrors"} (openapi의 Error)
    """
    try:
        data = response.json()
    except ValueError:
        data = None  # 프록시의 HTML 오류 페이지처럼 JSON이 아닌 경우

    if not isinstance(data, dict) or not isinstance(data.get("code"), str):
        return ToolError(
            response.status_code, _UNKNOWN_CODE, "Spring 오류 응답을 읽지 못했습니다"
        )
    return ToolError(
        response.status_code,
        data["code"],
        data.get("message", ""),  # get은 키가 없어도 오류가 나지 않는다
        data.get("requestId"),
        data.get("fieldErrors"),
    )
