"""공통 오류 형식 (API 명세 1절, openapi의 Error).

모든 오류 응답은 {"code", "message", "requestId", "fieldErrors"} 모양이고, 같은 요청 ID를
응답 헤더 X-Request-Id에도 싣는다. app/main.py가 register_error_handlers로 등록하고,
app/deps.py와 엔드포인트는 ApiError를 던진다. 없는 주소 같은 프레임워크 오류와 처리하지
않은 예외도 같은 모양으로 바꾼다. Spring의 @RestControllerAdvice에 해당한다.

오류 응답과 로그에는 받은 값(규칙 초안, 닉네임, 근거)을 넣지 않는다 (ai.md 6, 10절).
"""

import logging
import uuid

from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from starlette.exceptions import HTTPException
from starlette.middleware.base import RequestResponseEndpoint
from starlette.responses import Response

logger = logging.getLogger(__name__)

_INTERNAL_MESSAGE = "요청을 처리하지 못했습니다."
# 프레임워크가 내는 HTTPException의 상태 코드 → (API 명세 1절의 코드, 고정 문장).
# 405는 명세에 전용 코드가 없어 VALIDATION_ERROR를 쓰고 상태만 405로 둔다
_HTTP_ERRORS = {
    400: ("VALIDATION_ERROR", "요청 내용을 확인해 주세요."),
    404: ("RESOURCE_NOT_FOUND", "찾을 수 없습니다."),
    405: ("VALIDATION_ERROR", "허용되지 않는 요청 방식입니다."),
}


class ApiError(Exception):
    """호출자에게 그대로 알려도 되는 오류. message에는 받은 값을 넣지 않는다."""

    def __init__(self, status: int, code: str, message: str) -> None:
        """
        Args:
            status: HTTP 상태 코드
            code: API 명세 1절의 오류 코드. 예: "UNAUTHENTICATED"
            message: 사람이 읽을 고정 문장
        """
        super().__init__(code)
        self.status = status
        self.code = code
        self.message = message


def get_request_id(request: Request) -> str:
    """이 요청의 ID를 돌려준다. 처음 부를 때 만들어 request.state에 둔다.

    오류 응답과 로그를 서로 찾을 수 있게 하는 번호다. request.state는 요청 하나 동안만
    유지되는 저장 공간(HttpServletRequest의 attribute)이라 어디서 불러도 같은 값이 나온다.
    """
    if not hasattr(request.state, "request_id"):
        request.state.request_id = f"req_{uuid.uuid4().hex}"
    return request.state.request_id


def _error_response(
    request: Request,
    status: int,
    code: str,
    message: str,
    field_errors: list[dict[str, str]],
    headers: dict[str, str] | None = None,
) -> JSONResponse:
    """공통 형식의 응답을 만들고 요청 ID를 로그에 남긴다."""
    request_id = get_request_id(request)
    logger.info("error requestId=%s status=%d code=%s", request_id, status, code)
    return JSONResponse(
        status_code=status,
        content={
            "code": code,
            "message": message,
            "requestId": request_id,
            "fieldErrors": field_errors,
        },
        headers={**(headers or {}), "X-Request-Id": request_id},
    )


def register_error_handlers(app: FastAPI) -> None:
    """모든 오류를 공통 형식으로 바꾸는 처리기를 등록한다."""

    # @app.exception_handler(X)는 Spring의 @ExceptionHandler(X.class)
    @app.exception_handler(ApiError)
    async def handle_api_error(request: Request, error: ApiError) -> JSONResponse:
        return _error_response(request, error.status, error.code, error.message, [])

    # 없는 주소(404), 허용하지 않는 메서드(405), 읽을 수 없는 본문(400).
    # error.detail은 쓰지 않고 상태 코드별 고정 문장을 쓴다
    @app.exception_handler(HTTPException)
    async def handle_http_error(request: Request, error: HTTPException) -> JSONResponse:
        code, message = _HTTP_ERRORS.get(
            error.status_code, ("INTERNAL_ERROR", _INTERNAL_MESSAGE)
        )
        # error.headers에는 405의 Allow처럼 지켜야 하는 헤더가 있다
        return _error_response(
            request, error.status_code, code, message, [], error.headers
        )

    # 처리하지 않은 예외. exception_handler(Exception)은 응답 뒤에 예외를 다시 던져
    # uvicorn이 메시지가 든 스택을 찍는다. 그래서 미들웨어(서블릿 필터)에서 잡고 끝낸다
    @app.middleware("http")
    async def handle_unexpected_error(
        request: Request, call_next: RequestResponseEndpoint
    ) -> Response:
        try:
            return await call_next(request)
        except Exception as error:
            # 메시지와 스택에는 받은 값이 들어 있을 수 있어 클래스 이름만 남긴다
            logger.error(
                "unhandled requestId=%s error=%s",
                get_request_id(request),
                type(error).__name__,
            )
            return _error_response(
                request, 500, "INTERNAL_ERROR", _INTERNAL_MESSAGE, []
            )

    # FastAPI 기본 응답(422)은 input에 받은 값을 그대로 담으므로 반드시 바꿔 끼운다
    @app.exception_handler(RequestValidationError)
    async def handle_validation_error(
        request: Request, error: RequestValidationError
    ) -> JSONResponse:
        field_errors = []
        for item in error.errors():
            # loc는 ("body", "options", 0) 같은 위치다. 맨 앞의 "body"를 떼고 잇는다.
            # JSON 해석 실패의 loc는 글자 위치라 필드 이름이 아니고, 정의하지 않은 필드의
            # loc는 호출자가 보낸 키 이름이라 내용이 되돌아갈 수 있다. 둘 다 body로 적는다
            hidden = item["type"] in ("json_invalid", "extra_forbidden")
            path = () if hidden else item["loc"][1:]
            # item의 input, ctx에는 초안과 닉네임이 들어 있어 꺼내지 않는다
            field_errors.append(
                {
                    "field": ".".join(str(part) for part in path) or "body",
                    "reason": item["msg"],
                }
            )
        code, message = _HTTP_ERRORS[400]
        return _error_response(request, 400, code, message, field_errors)
