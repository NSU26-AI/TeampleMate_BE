"""구조화 출력(LLMClient.generate) 테스트. 대상 모듈은 app.llm.client다.

generate는 모델 답을 정해진 Pydantic 모델(Java의 DTO + Bean Validation)로 받는 메서드다.
Gemini는 tests/fakes.py의 FakeGemini로 대신하므로 실제 호출은 없다.
async def 테스트는 pytest-asyncio(pyproject의 asyncio_mode="auto")가 실행한다.
"""

import traceback
from collections.abc import Iterator
from typing import Any

import httpx2
import pytest
from google.genai import errors, types
from pydantic import BaseModel, ValidationError

from tests.fakes import FakeGemini, gemini_response, text_response

_MODEL = "test-model"
_INSTRUCTIONS = "답장을 분류한다"
# SENTINEL은 다른 곳에 우연히 나오지 않는 표식이다. 예외·로그에 보이면 원문이 샌 것이다
_INPUT = "SENTINEL-입력-원문"


# 아래 Item·Answer는 응답 스키마 생성에 실제로 들어가는 출력 모델이다.
# 클래스 docstring은 모델에게 전송되므로 설명은 # 주석으로 둔다.
# BaseModel을 상속하면 타입 선언대로 값을 검증한다.
class Item(BaseModel):
    label: str


class Answer(BaseModel):
    # 추가 필드 금지나 필수 지정을 따로 하지 않은 평범한 모델

    items: list[Item]
    note: str | None = None


# 모델이 정상으로 답한 JSON과 그것을 파싱했을 때의 기대 객체
_VALID = '{"items": [{"label": "DONE"}], "note": null}'
_EXPECTED = Answer(items=[Item(label="DONE")])


async def _generate(fake: FakeGemini) -> Answer:
    """FakeGemini를 주입한 LLMClient로 generate를 한 번 부른다."""
    from app.llm.client import LLMClient

    client = LLMClient(client=fake, model=_MODEL)
    return await client.generate(
        instructions=_INSTRUCTIONS, input=_INPUT, output_type=Answer
    )


def _assert_common_args(call: dict[str, Any]) -> None:
    """첫 호출과 재시도가 똑같이 지켜야 하는 호출 인자를 확인한다."""
    assert call["model"] == _MODEL
    assert call["contents"] == _INPUT
    config = call["config"]
    assert isinstance(config, types.GenerateContentConfig)
    assert config.temperature == 0
    assert config.system_instruction == _INSTRUCTIONS
    assert config.response_mime_type == "application/json"
    assert config.response_json_schema == Answer.model_json_schema()
    # 지난 대화나 입력을 Google 쪽에 캐시해 두고 참조하지 않는다
    assert config.cached_content is None


def _object_schemas(node: Any) -> Iterator[dict[str, Any]]:
    """스키마 안의 모든 객체 정의를 중첩까지 찾는다.

    yield는 값을 하나씩 돌려주는 생성기, yield from은 하위 생성기의 값을 그대로 넘긴다(재귀 순회).
    """
    if isinstance(node, dict):
        if node.get("type") == "object":
            yield node
        for child in node.values():
            yield from _object_schemas(child)
    elif isinstance(node, list):
        for child in node:
            yield from _object_schemas(child)


async def test_호출_인자가_재현성_규칙을_지키고_검증된_모델을_돌려준다() -> None:
    """설정한 모델, temperature 0, system_instruction, JSON 응답 스키마로 호출하고 검증된 모델을 돌려준다.

    temperature 0은 시연 재현성(CLAUDE.md 7절)이다. response_mime_type과 response_json_schema는
    모델이 스키마 모양의 JSON으로만 답하게 하는 설정이다.
    막는 사고: 호출 설정이 바뀌어 같은 입력에 다른 행동이 나오거나, 자유 문장이 돌아오는 것.
    """
    fake = FakeGemini(text_response(_VALID))

    result = await _generate(fake)

    assert result == _EXPECTED
    assert len(fake.calls) == 1
    _assert_common_args(fake.calls[0])


async def test_응답_스키마에_중첩_객체까지_실린다() -> None:
    """response_json_schema에는 최상위와 중첩 객체의 필드 정의가 모두 들어 있다.

    객체 수 2개 확인은 중첩 객체(Item)의 정의가 빠지지 않았다는 뜻이다.
    막는 사고: 중첩 객체의 모양을 모델에게 알려 주지 않아 답이 계속 검증에 실패하는 것.
    """
    fake = FakeGemini(text_response(_VALID))

    await _generate(fake)

    schema = fake.calls[0]["config"].response_json_schema
    objects = list(_object_schemas(schema))
    assert len(objects) == 2
    assert sorted(sorted(node["properties"]) for node in objects) == [
        ["items", "note"],
        ["label"],
    ]


async def test_추론_part를_빼고_나머지_글을_이어_붙여_읽는다() -> None:
    """thought=True인 part는 버리고, 나머지 text part를 순서대로 이어 붙여 검증한다.

    Gemini는 추론 요약과 답을 같은 parts 목록에 섞어 줄 수 있고, 답이 여러 part로 나뉠 수 있다.
    막는 사고: 추론 글이 JSON 앞에 붙어 검증에 실패하거나, 답의 앞 조각만 읽는 것.
    """
    fake = FakeGemini(
        gemini_response(
            {"text": "먼저 분류 기준을 생각한다", "thought": True},
            {"text": _VALID[:20]},
            {"text": _VALID[20:]},
        )
    )

    result = await _generate(fake)

    assert result == _EXPECTED
    assert len(fake.calls) == 1


# 재시도 대상이 되는 응답 모음. 아래 두 테스트가 같은 목록을 쓰며 dict의 키가 테스트 ID가 된다.
# 정상 JSON(_VALID)이 들어 있어도 finish_reason이 STOP이 아니면 쓰지 않는다
_FAILURES = {
    "JSON_아님": text_response("JSON이 아닌 문장"),
    "스키마_불일치": text_response('{"items": "목록이 아님", "note": null}'),
    "빈_출력": text_response(""),
    "추론_part만": gemini_response({"text": _VALID, "thought": True}),
    "MAX_TOKENS": text_response(_VALID, finish_reason="MAX_TOKENS"),
    "SAFETY": text_response(_VALID, finish_reason="SAFETY"),
    "finish_reason_없음": text_response(_VALID, finish_reason=None),
    "candidates_없음": types.GenerateContentResponse(),
    "candidates_빈_목록": types.GenerateContentResponse(candidates=[]),
    "content_없음": types.GenerateContentResponse(
        candidates=[types.Candidate(finish_reason="STOP")]
    ),
    "parts_없음": types.GenerateContentResponse(
        candidates=[
            types.Candidate(content=types.Content(role="model"), finish_reason="STOP")
        ]
    ),
    "parts_빈_목록": gemini_response(),
}


@pytest.mark.parametrize("first", _FAILURES.values(), ids=_FAILURES.keys())
async def test_한_번_실패하면_한_번_재시도해_성공한다(
    first: types.GenerateContentResponse,
) -> None:
    """검증 실패, 빈 응답, STOP이 아닌 finish_reason은 1회 재시도하고, 재시도도 같은 규칙을 지킨다.

    MAX_TOKENS는 답이 중간에 끊긴 상태라 JSON이 맞아 보여도 쓰지 않는다.
    막는 사고: 일시적인 형식 오류가 곧바로 작업 실패가 되거나, 재시도 요청에서만 규칙이 빠지는 것.
    """
    fake = FakeGemini(first, text_response(_VALID))

    result = await _generate(fake)

    assert result == _EXPECTED
    assert len(fake.calls) == 2
    _assert_common_args(fake.calls[1])


@pytest.mark.parametrize("failure", _FAILURES.values(), ids=_FAILURES.keys())
async def test_두_번_실패하면_EXTRACTION_FAILED(
    failure: types.GenerateContentResponse,
) -> None:
    """두 번 모두 실패하면 세 번째 호출 없이 ExtractionFailedError를 낸다.

    막는 사고: 무한 재시도로 비용과 시간이 늘거나, 실패한 답이 결과로 쓰이는 것.
    """
    from app.llm.client import ExtractionFailedError

    fake = FakeGemini(failure, failure)

    with pytest.raises(ExtractionFailedError) as error:
        await _generate(fake)

    assert error.value.code == "EXTRACTION_FAILED"
    assert len(fake.calls) == 2


async def test_예외에_입력과_출력_원문이_없다() -> None:
    """예외 문자열과 로그에 남는 traceback에 입력 원문(모델이 되풀이한 것 포함)이 없다.

    __cause__/__context__는 Java의 cause처럼 예외에 딸린 원래 예외다.
    막는 사고: 고충 같은 민감한 입력이 오류 로그에 남는 것(CLAUDE.md 6·7절).
    """
    from app.llm.client import ExtractionFailedError

    echoed = text_response(f'{{"items": "{_INPUT}", "note": null}}')
    fake = FakeGemini(echoed, echoed)

    with pytest.raises(ExtractionFailedError) as error:
        await _generate(fake)

    logged = "".join(traceback.format_exception(error.value))
    for text in (str(error.value), repr(error.value), logged):
        assert _INPUT not in text
        assert _INSTRUCTIONS not in text
    # 출력만 감춘 연쇄도 객체에는 원문이 남으므로 연쇄 자체가 없어야 한다
    assert error.value.__cause__ is None
    assert error.value.__context__ is None


@pytest.mark.parametrize(
    "failure",
    [
        errors.ServerError(503, {"error": {"code": 503, "status": "UNAVAILABLE"}}),
        errors.ClientError(429, {"error": {"code": 429, "status": "RESOURCE_EXHAUSTED"}}),
        httpx2.ConnectError("연결 실패"),
    ],
    ids=["서버_503", "한도_429", "연결_실패"],
)
async def test_통신_오류는_재시도하지_않고_그대로_올린다(failure: Exception) -> None:
    """통신 오류는 EXTRACTION_FAILED로 바꾸지 않고 이 계층에서는 다시 부르지 않고 그대로 올린다.

    이 계층의 재시도는 답의 내용이 잘못된 경우에만 한다. APIError는 Google이 오류 응답을 준 것,
    ConnectError는 SDK가 쓰는 HTTP 라이브러리(httpx2)가 연결에 실패한 것이다.
    막는 사고: 네트워크 장애나 하루 한도 초과를 추출 실패로 잘못 알려 원인을 숨기는 것.
    """
    fake = FakeGemini(failure)

    with pytest.raises(type(failure)) as error:
        await _generate(fake)

    assert error.value is failure
    assert len(fake.calls) == 1


def _sdk_parse_error() -> ValidationError:
    """SDK가 응답을 자기 타입으로 바꾸다 실패할 때의 예외. 입력 원문이 메시지에 담긴다."""
    try:
        gemini_response({"function_call": {"name": "x", "args": _INPUT}})
    except ValidationError as error:
        assert _INPUT in str(error)  # 원문이 담긴 예외여야 아래 테스트가 의미 있다
        return error
    raise AssertionError("ValidationError가 나지 않았습니다")


async def test_SDK_내부_파싱_오류는_한_번_재시도한다() -> None:
    """generate_content 자체가 ValidationError를 던져도 잘못된 답과 같이 1회 재시도한다.

    막는 사고: 모델 원문이 담긴 SDK 예외가 그대로 로그까지 올라가는 것.
    """
    fake = FakeGemini(_sdk_parse_error(), text_response(_VALID))

    assert await _generate(fake) == _EXPECTED
    assert len(fake.calls) == 2
    _assert_common_args(fake.calls[1])


async def test_SDK_내부_파싱_오류가_반복되면_원문_없이_EXTRACTION_FAILED() -> None:
    """두 번 모두 SDK 파싱에 실패하면 원래 예외를 연결하지 않고 ExtractionFailedError를 낸다.

    막는 사고: 예외 연쇄에 남은 모델 원문(고충 내용 등)이 traceback에 찍히는 것.
    """
    from app.llm.client import ExtractionFailedError

    fake = FakeGemini(_sdk_parse_error(), _sdk_parse_error())

    with pytest.raises(ExtractionFailedError) as error:
        await _generate(fake)

    assert len(fake.calls) == 2
    assert _INPUT not in "".join(traceback.format_exception(error.value))
    assert error.value.__cause__ is None
    assert error.value.__context__ is None
