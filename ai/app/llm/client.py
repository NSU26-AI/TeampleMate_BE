"""OpenAI Responses API 클라이언트 (구조화 출력, 도구 선택).

AI(LLM)를 부르는 코드는 전부 이 파일을 거친다. 하는 일은 두 가지다.

    generate()     "정해진 JSON 모양으로 답해" (검토 결과, 추출, 분류)
    choose_tool()  "이 도구들 중에서 골라"     (팀 매니저의 판단)

두 메서드 모두 _request() 하나를 거치므로, 아래 규칙이 한 곳에서 지켜진다.
    - temperature=0 : 같은 입력에 되도록 같은 답 (시연 재현성)
    - store=False   : 응답을 OpenAI에 대화 기록으로 저장하지 않음. 제공자 측의 별도 보관
                      (오남용 모니터링 등)까지 막는 것은 아니므로 고충 원문은 넣지 않는다
    - 미완료 응답이나 형식에 맞지 않는 답이면 1번 더, 그래도 실패하면
      EXTRACTION_FAILED (PRD). 통신 오류는 그대로 올린다

`async def`는 결과를 기다리는 동안 다른 요청을 처리할 수 있는 함수이고,
부를 때 `await`를 붙인다.
"""

import json
from collections.abc import Callable
from typing import Any, TypeVar

import openai
from openai import AsyncOpenAI
from openai.types.responses import Response
from pydantic import BaseModel

from app.tools.spec import ToolCall, ToolChoice, ToolSpec

# 제네릭 타입 변수. Java의 <T extends BaseModel>, <R>에 해당한다
T = TypeVar("T", bound=BaseModel)
R = TypeVar("R")

# 첫 호출 1회 + 자동 재시도 1회
_MAX_ATTEMPTS = 2


class ExtractionFailedError(Exception):
    """재시도 후에도 구조화 출력을 얻지 못했다. 프롬프트와 모델 원문은 담지 않는다."""

    # Spring에 알릴 오류 코드. 화면에서는 "직접 입력해 주세요"로 이어진다
    code = "EXTRACTION_FAILED"

    def __init__(self) -> None:
        # __init__은 생성자, self는 Java의 this
        super().__init__("구조화 출력을 얻지 못했습니다")


class LLMClient:
    """LLM 호출 공통 진입점."""

    def __init__(self, *, client: AsyncOpenAI, model: str) -> None:
        """OpenAI SDK 객체와 모델 이름을 밖에서 받는다(생성자 주입).

        안에서 직접 만들지 않으므로 테스트는 가짜 객체를 넣을 수 있다.
        model은 Settings.model_id를 넘긴다. 여기에 모델 이름을 적지 않는다.
        """
        self._client = client
        self._model = model

    async def generate(
        self, *, instructions: str, input: str, output_type: type[T]
    ) -> T:
        """strict JSON Schema로 호출해 검증된 모델을 돌려준다. 통신 오류는 그대로 올린다.

        Args:
            instructions: 역할과 규칙 (시스템 프롬프트)
            input: 이번에 처리할 내용
            output_type: 받고 싶은 모양의 Pydantic 클래스 (예: ReviewResult)

        Returns:
            output_type의 객체. 형식 검사를 통과한 것만 나온다

        Raises:
            ExtractionFailedError: 2번 모두 형식에 맞는 답을 못 받음
        """
        # Pydantic 클래스를 "이 모양으로만 답해"라는 JSON Schema로 바꾼다
        schema = _strict_schema(output_type)
        return await self._request(
            # lambda는 익명 함수. 응답 글자(JSON)를 객체로 바꾸면서 형식을 검사한다
            lambda response: output_type.model_validate_json(response.output_text),
            instructions=instructions,
            input=input,
            text={
                "format": {
                    "type": "json_schema",
                    "name": output_type.__name__,  # 클래스 이름
                    "strict": True,  # 스키마를 벗어난 답을 만들지 못하게 한다
                    "schema": schema,
                }
            },
        )

    async def choose_tool(
        self,
        *,
        instructions: str,
        input_items: list[dict[str, Any]],
        tools: list[ToolSpec],
    ) -> ToolChoice:
        """넘긴 도구만 노출해 최대 1개를 고르게 한다. 통신 오류는 그대로 올린다.

        AI는 도구를 직접 실행하지 않는다. "이걸 불러줘"라는 답만 하고,
        실행은 그래프의 execute 노드가 한다.

        Args:
            instructions: 팀 매니저의 역할과 규칙
            input_items: 지금까지의 대화와 도구 결과
            tools: 이번에 허용할 도구들

        Raises:
            ExtractionFailedError: 2번 모두 읽을 수 있는 답을 못 받음
        """
        return await self._request(
            _parse_tool_choice,
            instructions=instructions,
            input=input_items,
            # 한 번에 하나만 고르게 한다. 그래야 순서·한도·멱등키가 단순해진다
            parallel_tool_calls=False,
            # ToolSpec을 OpenAI가 요구하는 모양으로 바꾼다 (Java의 stream().map())
            # is_write는 우리만 쓰는 값이라 보내지 않는다
            tools=[
                {
                    "type": "function",
                    "name": tool.name,
                    "description": tool.description,
                    "parameters": _strict_schema(tool.args_model),
                    "strict": True,
                }
                for tool in tools
            ],
        )

    async def _request(self, parse: Callable[[Response], R], **params: Any) -> R:
        """호출하고 해석한다. 미완료 응답이나 해석 실패(ValueError)는 1회 재시도한다.

        Args:
            parse: 응답을 원하는 객체로 바꾸는 함수. 못 바꾸면 ValueError를 낸다
            **params: 나머지 이름 붙은 인자를 딕셔너리로 받아 SDK에 그대로 넘긴다
        """
        for _ in range(_MAX_ATTEMPTS):  # _ 는 "반복 번호는 안 쓴다"는 표시
            # 통신 오류는 여기서 잡지 않으므로 그대로 호출자에게 올라간다
            response = await self._client.responses.create(
                model=self._model, temperature=0, store=False, **params
            )
            if response.status != "completed":
                continue  # 답이 잘렸거나 실패 → 다시 시도
            try:
                return parse(response)
            except ValueError:
                # 검증·파싱 오류에는 모델 출력이 들어 있어 보관하거나 연쇄하지 않는다
                # (Pydantic의 검증 오류도 ValueError의 한 종류다)
                continue

        # except 블록 밖에서 올려야 __context__에 원문이 남지 않는다
        # (__context__는 Java의 cause처럼 직전 예외가 자동으로 붙는 자리)
        raise ExtractionFailedError()


def _strict_schema(model: type[BaseModel]) -> dict[str, Any]:
    """SDK의 공개 함수로 중첩까지 strict 조건을 맞춘 스키마를 얻는다.

    strict 조건: 모든 필드가 필수이고, 정의하지 않은 필드는 금지.
    """
    return openai.pydantic_function_tool(model)["function"]["parameters"]


def _parse_tool_choice(response: Response) -> ToolChoice:
    """응답에서 도구 호출을 읽는다.

    호출이 2개 이상이거나 인자가 JSON 객체가 아니면 ValueError를 낸다.
    """
    # 응답에는 여러 종류의 항목(글, 추론, 도구 호출)이 섞여 있어 도구 호출만 거른다
    calls = [item for item in response.output if item.type == "function_call"]
    if len(calls) > 1:
        # 하나만 처리하면 나머지는 결과 없이 남아 다음 요청이 거절된다
        raise ValueError("도구 호출이 2개 이상입니다")

    call = None
    for item in calls:  # 0개 아니면 1개
        args = json.loads(item.arguments)  # 인자는 문자열(JSON)로 온다
        if not isinstance(args, dict):  # isinstance는 Java의 instanceof
            raise ValueError("도구 인자가 객체가 아닙니다")
        call = ToolCall(name=item.name, args=args, call_id=item.call_id)
    # to_dict는 서버가 주지 않은 필드를 None으로 채우지 않는다
    return ToolChoice(
        call=call,
        output_items=[item.to_dict(mode="json") for item in response.output],
    )
