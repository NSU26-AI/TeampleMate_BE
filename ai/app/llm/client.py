"""Gemini(google-genai SDK) 클라이언트 (구조화 출력, 도구 선택, 도구 결과 항목).

AI(LLM)를 부르는 코드는 전부 이 파일을 거친다. 하는 일은 세 가지다.

    generate()          "정해진 JSON 모양으로 답해" (검토 결과, 추출, 분류)
    choose_tool()       "이 도구들 중에서 골라"     (팀 매니저의 판단)
    tool_result_item()  도구를 실행한 결과를 모델에게 돌려줄 모양으로 만든다

제공자(Google)마다 다른 요청·응답 모양은 이 파일 밖으로 새지 않게 한다. 그래프
(app/graphs/team_manager.py)는 SDK를 import하지 않고 여기서 만든 dict만 이어 붙인다.

generate와 choose_tool은 _request() 하나를 거치므로, 아래 규칙이 한 곳에서 지켜진다.
    - temperature=0 : 같은 입력에 되도록 같은 답 (시연 재현성, ai.md 7절)
    - 정상 완료(STOP)가 아니거나 형식에 맞지 않는 답이면 1번 더, 그래도 실패하면
      EXTRACTION_FAILED (PRD). 통신 오류는 그대로 올린다
예외가 하나 있다. choose_tool만 호출 한도 오류(429)와 일시 장애(503)에서 30초 기다렸다가
한 번 더 부른다.

── 입력 데이터 주의 (ai.md 6절) ──
Gemini generate_content에는 "이 요청을 저장하지 말라"고 지정하는 설정(OpenAI의 store=False
같은 것)이 없다. 게다가 무료 키로 보낸 입력과 출력은 Google 제품 개선에 쓰일 수 있다.
그래서 고충 원문은 어떤 경우에도 넣지 않고(유형과 요약만), 무료 키로 시험할 때는 실제
팀원 개인정보 없이 가짜 데이터만 쓴다.

`async def`는 결과를 기다리는 동안 다른 요청을 처리할 수 있는 함수이고,
부를 때 `await`를 붙인다. SDK의 비동기 API는 client.aio 아래에 있다.
"""

import asyncio
import logging
from collections.abc import Awaitable, Callable
from typing import Any, TypeVar

from google import genai
from google.genai import errors as genai_errors
from google.genai import types
from pydantic import BaseModel, ValidationError

from app.tools.spec import ToolCall, ToolChoice, ToolSpec

# 제네릭 타입 변수. Java의 <T extends BaseModel>, <R>에 해당한다
T = TypeVar("T", bound=BaseModel)
R = TypeVar("R")

# 첫 호출 1회 + 자동 재시도 1회
_MAX_ATTEMPTS = 2

# 다시 부르는 HTTP 상태 코드. 429는 호출 한도 초과, 503은 모델의 일시 장애다
_RETRYABLE_STATUS_CODES = (429, 503)

# 위 오류 뒤에 다시 부르기까지 기다리는 시간(초). Spring이 AI 서버의 답을 90초까지만
# 기다리므로 대기는 LLMClient 하나(=실행 1번)에서 429·503을 합쳐 한 번만 한다
_RETRY_WAIT_SECONDS = 30

logger = logging.getLogger(__name__)


class ExtractionFailedError(Exception):
    """재시도 후에도 구조화 출력을 얻지 못했다. 프롬프트와 모델 원문은 담지 않는다."""

    # Spring에 알릴 오류 코드. 화면에서는 "직접 입력해 주세요"로 이어진다
    code = "EXTRACTION_FAILED"

    def __init__(self) -> None:
        # __init__은 생성자, self는 Java의 this
        super().__init__("구조화 출력을 얻지 못했습니다")


class LLMClient:
    """LLM 호출 공통 진입점."""

    def __init__(
        self,
        *,
        client: genai.Client,
        model: str,
        sleep: Callable[[float], Awaitable[None]] = asyncio.sleep,
    ) -> None:
        """Google SDK 객체와 모델 이름을 밖에서 받는다(생성자 주입).

        안에서 직접 만들지 않으므로 테스트는 가짜 객체를 넣을 수 있다.
        model은 Settings.model_id를 넘긴다. 여기에 모델 이름을 적지 않는다.
        sleep은 429·503 뒤에 기다리는 함수다. 테스트는 실제로 기다리지 않는 가짜를 넣는다.

        이 객체는 요청마다 새로 만든다(app/deps.py의 get_llm_client). 429·503 재시도를 이미
        했는지를 객체에 적어 두므로, 여러 요청이 함께 쓰면 서버 전체에서 한 번이 된다.
        """
        self._client = client
        self._model = model
        self._sleep = sleep
        self._transient_retried = False

    async def generate(
        self, *, instructions: str, input: str | list[types.Part], output_type: type[T]
    ) -> T:
        """JSON Schema를 지정해 호출하고 검증된 모델을 돌려준다. 통신 오류는 그대로 올린다.

        Args:
            instructions: 역할과 규칙 (시스템 프롬프트)
            input: 이번에 처리할 내용
            output_type: 받고 싶은 모양의 Pydantic 클래스 (예: ReviewResult)

        Returns:
            output_type의 객체. 형식 검사를 통과한 것만 나온다

        Raises:
            ExtractionFailedError: 2번 모두 형식에 맞는 답을 못 받음
        """

        def parse(content: types.Content) -> T:
            # 답이 여러 조각(part)으로 나뉠 수 있어 순서대로 잇는다. thought=True는
            # 모델의 추론 요약이라 답이 아니므로 뺀다
            text = "".join(
                part.text for part in content.parts if part.text and not part.thought
            )
            # 글자(JSON)를 객체로 바꾸면서 형식을 검사한다. 빈 문자열도 여기서 실패한다
            return output_type.model_validate_json(text)

        return await self._request(
            parse,
            contents=input,
            config=types.GenerateContentConfig(
                system_instruction=instructions,
                temperature=0,
                # 아래 두 줄이 "이 모양의 JSON으로만 답해"라는 설정이다. 스키마를 보내도
                # 내용이 맞는다는 보장은 없어 parse에서 Pydantic으로 다시 검증한다
                response_mime_type="application/json",
                response_json_schema=output_type.model_json_schema(),
            ),
        )

    async def choose_tool(
        self,
        *,
        instructions: str,
        input_items: list[dict[str, Any]],
        tools: list[ToolSpec],
    ) -> ToolChoice:
        """넘긴 도구만 노출해 최대 1개를 고르게 한다. 통신 오류는 그대로 올린다.

        호출 한도 오류(429)나 일시 장애(503)가 나면 30초 뒤에 같은 요청을 한 번 더 보낸다.
        객체 하나에서 두 오류를 합쳐 한 번뿐이라, 같은 실행의 다음 도구 선택에서 또 429나
        503이면 바로 올린다. 다시 하는 것은 모델 호출뿐이고 도구 실행은 이 메서드 밖이라 쓰기가 중복되지 않는다.

        AI는 도구를 직접 실행하지 않는다. "이걸 불러줘"라는 답만 하고,
        실행은 그래프의 execute 노드가 한다.

        Args:
            instructions: 팀 매니저의 역할과 규칙
            input_items: 지금까지의 대화와 도구 결과 (Gemini의 Content 모양 dict 목록)
            tools: 이번에 허용할 도구들

        Raises:
            ExtractionFailedError: 2번 모두 읽을 수 있는 답을 못 받음
            google.genai.errors.APIError: 모델 호출 실패. 429·503은 재시도까지 실패했거나
                이미 재시도를 쓴 경우
        """
        # ToolSpec을 Gemini의 함수 선언으로 바꾼다 (Java의 stream().map())
        # is_write는 우리만 쓰는 값이라 보내지 않는다
        declarations = [
            types.FunctionDeclaration(
                name=tool.name,
                description=tool.description,
                parameters_json_schema=tool.args_model.model_json_schema(),
            )
            for tool in tools
        ]
        return await self._request(
            _parse_tool_choice,
            retry_transient=True,
            contents=input_items,
            config=types.GenerateContentConfig(
                system_instruction=instructions,
                temperature=0,
                tools=[types.Tool(function_declarations=declarations)],
                # AUTO: 도구를 부를지 문장으로 답할지(=할 일 없음) 모델이 정한다
                tool_config=types.ToolConfig(
                    function_calling_config=types.FunctionCallingConfig(
                        mode=types.FunctionCallingConfigMode.AUTO
                    )
                ),
                # SDK가 함수를 스스로 실행하는 기능은 끈다. 실행과 도구 8회·쓰기 3회
                # 한도(CLAUDE.md 7절)는 그래프가 관리한다
                automatic_function_calling=types.AutomaticFunctionCallingConfig(
                    disable=True
                ),
            ),
        )

    async def _request(
        self,
        parse: Callable[[types.Content], R],
        *,
        contents: Any,
        config: types.GenerateContentConfig,
        retry_transient: bool = False,
    ) -> R:
        """호출하고 해석한다. 미완료 응답이나 해석 실패는 1회 재시도한다.

        Args:
            parse: 모델의 content를 원하는 객체로 바꾸는 함수. 못 바꾸면 ValueError를 낸다
            contents: 이번 요청의 입력
            config: 호출 설정. 첫 호출과 재시도에 같은 것을 쓴다
            retry_transient: True면 429·503에서 기다렸다가 한 번 더 부른다(_send)
        """
        for _ in range(_MAX_ATTEMPTS):  # _ 는 "반복 번호는 안 쓴다"는 표시
            # 통신 오류는 여기서 잡지 않으므로 그대로 호출자에게 올라간다
            try:
                response = await self._send(
                    contents=contents,
                    config=config,
                    retry_transient=retry_transient,
                )
            except ValidationError:
                # SDK가 응답을 자기 타입으로 바꾸다 실패하면 여기로 온다. 예외 메시지에
                # 모델 원문이 들어 있어 올려 보내지 않고, 잘못된 답과 똑같이 재시도한다
                continue
            try:
                return parse(_completed_content(response))
            except ValueError:
                # 검증·파싱 오류에는 모델 출력이 들어 있어 보관하거나 연쇄하지 않는다
                # (Pydantic의 검증 오류도 ValueError의 한 종류다)
                continue

        # except 블록 밖에서 올려야 __context__에 원문이 남지 않는다
        # (__context__는 Java의 cause처럼 직전 예외가 자동으로 붙는 자리)
        raise ExtractionFailedError()

    async def _send(
        self,
        *,
        contents: Any,
        config: types.GenerateContentConfig,
        retry_transient: bool,
    ) -> types.GenerateContentResponse:
        """모델을 한 번 부른다. 허용된 경우에만 429·503 뒤에 기다렸다가 한 번 더 부른다.

        SDK 자체 재시도는 꺼져 있다(deps.py가 retry_options를 주지 않는다). 그래서 재시도는
        여기 한 곳뿐이다. 이 재시도는 형식 오류 재시도(_MAX_ATTEMPTS) 횟수에 들지 않는다.
        """

        async def call() -> types.GenerateContentResponse:
            return await self._client.aio.models.generate_content(
                model=self._model, contents=contents, config=config
            )

        try:
            return await call()
        except genai_errors.APIError as error:
            # code는 HTTP 상태 코드다(429는 ClientError, 503은 ServerError로 오고 둘 다
            # APIError다). 다른 코드거나 재시도를 못 쓰면 그대로 올린다
            if (
                error.code not in _RETRYABLE_STATUS_CODES
                or not retry_transient
                or self._transient_retried
            ):
                raise
            status_code = error.code  # except 블록을 벗어나면 error는 사라진다

        # except 블록 밖에서 다시 불러야, 두 번째 예외의 __context__에 첫 예외(메시지에
        # 입력이 섞일 수 있다)가 붙지 않는다
        self._transient_retried = True
        # 상태 코드와 다시 부른다는 사실만 남긴다. 예외 메시지와 본문은 남기지 않는다 (ai.md 6절)
        logger.warning(
            "llm_retry code=%s retry_in_seconds=%s", status_code, _RETRY_WAIT_SECONDS
        )
        await self._sleep(_RETRY_WAIT_SECONDS)
        return await call()


def tool_result_item(name: str, call_id: str, output: str) -> dict[str, Any]:
    """도구 실행 결과를 다음 요청의 contents에 실을 항목으로 만든다.

    Args:
        name: 모델이 부른 도구 이름
        call_id: 모델이 붙인 호출 번호. 없었으면 ""
        output: 결과 문자열 (성공한 결과나 오류 요약)

    Returns:
        role="user"인 Content 모양의 dict. 체크포인트에 그대로 저장할 수 있다
    """
    function_response: dict[str, Any] = {"name": name, "response": {"output": output}}
    # 모델이 id를 주지 않았으면 키 자체를 뺀다. 빈 값을 지어 넣지 않는다
    if call_id:
        function_response["id"] = call_id
    return {"role": "user", "parts": [{"function_response": function_response}]}


def _completed_content(response: types.GenerateContentResponse) -> types.Content:
    """정상 완료된 첫 번째 후보(candidate)의 content를 꺼낸다.

    후보가 없거나, 종료 사유가 STOP이 아니거나(토큰 한도, 안전 차단, 깨진 함수 호출 등),
    내용이 비어 있으면 ValueError를 낸다. 끊긴 답은 JSON이 맞아 보여도 쓰지 않는다.
    """
    if not response.candidates:  # None과 빈 목록을 함께 거른다
        raise ValueError("응답 후보가 없습니다")
    candidate = response.candidates[0]
    if candidate.finish_reason != types.FinishReason.STOP:
        raise ValueError("정상 완료된 응답이 아닙니다")
    if candidate.content is None or not candidate.content.parts:
        raise ValueError("응답 내용이 없습니다")
    return candidate.content


def _parse_tool_choice(content: types.Content) -> ToolChoice:
    """모델의 content에서 도구 호출을 읽는다.

    호출이 2개 이상이거나 도구 이름이 없으면 ValueError를 낸다.
    """
    # content에는 여러 종류의 part(글, 추론, 도구 호출)가 섞여 있어 도구 호출만 거른다
    calls = [part.function_call for part in content.parts if part.function_call]
    if len(calls) > 1:
        # 하나만 처리하면 나머지는 결과 없이 남아 다음 요청이 거절된다.
        # Gemini에는 병렬 호출을 끄는 설정이 없어 여기서 막는다
        raise ValueError("도구 호출이 2개 이상입니다")

    call = None
    for item in calls:  # 0개 아니면 1개
        if not item.name:
            raise ValueError("도구 이름이 없습니다")
        # 인자 없는 호출은 args가 None으로 온다. 필수 인자 검사는 그래프가 한다
        call = ToolCall(name=item.name, args=item.args or {}, call_id=item.id or "")

    # Gemini는 대화를 서버에 두지 않아, 받은 content(추론 서명 포함)를 다음 요청에 그대로
    # 다시 보내야 한다. mode="json"은 서명(bytes)을 base64 문자열로 바꿔 체크포인트에 담게 한다.
    # exclude_unset은 서버가 주지 않은 필드만 뺀다. exclude_none을 쓰면 도구 인자 안의
    # null 값까지 지워져 모델이 보낸 것과 달라진다
    output = content.model_dump(mode="json", exclude_unset=True)
    if not output.get("role"):
        output["role"] = "model"
    return ToolChoice(call=call, output_items=[output])
