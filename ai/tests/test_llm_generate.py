"""구조화 출력(LLMClient.generate) 테스트. 대상 모듈은 app.llm.client다.

generate는 모델 답을 정해진 Pydantic 모델(Java의 DTO + Bean Validation)로 받는 메서드다.
OpenAI는 tests/fakes.py의 FakeOpenAI로 대신하므로 실제 호출은 없다.
async def 테스트는 pytest-asyncio(pyproject의 asyncio_mode="auto")가 실행한다.
"""

import re
import traceback
from collections.abc import Iterator
from typing import Any

import httpx
import openai
import pytest
from pydantic import BaseModel

from tests.fakes import FakeOpenAI, FakeResponse

_MODEL = "test-model"
_INSTRUCTIONS = "답장을 분류한다"
# SENTINEL은 다른 곳에 우연히 나오지 않는 표식이다. 예외·로그에 보이면 원문이 샌 것이다
_INPUT = "SENTINEL-입력-원문"


# 아래 Item·Answer는 strict 스키마 생성에 실제로 들어가는 출력 모델이다.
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


async def _generate(fake: FakeOpenAI) -> Answer:
    """FakeOpenAI를 주입한 LLMClient로 generate를 한 번 부른다."""
    from app.llm.client import LLMClient

    client = LLMClient(client=fake, model=_MODEL)
    return await client.generate(
        instructions=_INSTRUCTIONS, input=_INPUT, output_type=Answer
    )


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


async def test_호출_인자가_재현성과_비저장_규칙을_지킨다() -> None:
    """설정한 모델, temperature 0, store=False, strict JSON Schema로 호출하고 검증된 모델을 돌려준다.

    temperature 0은 시연 재현성(CLAUDE.md 7절), store=False는 OpenAI에 대화를 남기지 않는 설정이다.
    strict는 모델이 스키마를 벗어난 JSON을 내지 못하게 하는 옵션이다.
    막는 사고: 호출 설정이 바뀌어 같은 입력에 다른 행동이 나오거나 응답이 OpenAI에 대화 기록으로 저장되는 것.
    """
    fake = FakeOpenAI(FakeResponse(_VALID))

    result = await _generate(fake)

    assert result == _EXPECTED
    assert len(fake.calls) == 1
    call = fake.calls[0]
    assert call["model"] == _MODEL
    assert call["instructions"] == _INSTRUCTIONS
    assert call["input"] == _INPUT
    assert call["temperature"] == 0
    assert call["store"] is False
    output_format = call["text"]["format"]
    assert output_format["type"] == "json_schema"
    assert output_format["strict"] is True
    assert re.fullmatch(r"[a-zA-Z0-9_-]{1,64}", output_format["name"])


async def test_스키마가_strict_모드_조건을_만족한다() -> None:
    """strict 스키마는 중첩 객체까지 추가 필드를 금지하고 모든 필드를 필수로 둔다.

    additionalProperties=False와 '전 필드 required'는 OpenAI strict 모드의 요구 조건이다.
    막는 사고: 최상위만 맞고 중첩 객체가 조건을 어겨 실제 API가 요청을 거절하는 것(Fake는 거절하지
    않으므로 여기서 잡는다). 객체 수 2개 확인은 순회가 중첩 객체를 빠뜨리지 않았다는 뜻이다.
    """
    fake = FakeOpenAI(FakeResponse(_VALID))

    await _generate(fake)

    schema = fake.calls[0]["text"]["format"]["schema"]
    objects = list(_object_schemas(schema))
    assert len(objects) == 2
    for node in objects:
        assert node["additionalProperties"] is False
        assert set(node["required"]) == set(node["properties"])


@pytest.mark.parametrize(
    "first",
    [
        FakeResponse("JSON이 아닌 문장"),
        FakeResponse('{"items": "목록이 아님", "note": null}'),
        FakeResponse(""),
        FakeResponse(_VALID, status="incomplete"),
        FakeResponse(_VALID, status="failed"),
    ],
    ids=["JSON_아님", "스키마_불일치", "빈_출력", "incomplete", "failed"],
)
async def test_한_번_실패하면_한_번_재시도해_성공한다(first: FakeResponse) -> None:
    """검증 실패나 completed가 아닌 status는 1회 재시도하고, 재시도 요청도 같은 규칙을 지킨다.

    incomplete는 답이 중간에 끊긴 상태라 JSON이 맞아 보여도 쓰지 않는다.
    막는 사고: 일시적인 형식 오류가 곧바로 작업 실패가 되거나, 재시도 요청에서만 규칙이 빠지는 것.
    """
    fake = FakeOpenAI(first, FakeResponse(_VALID))

    result = await _generate(fake)

    assert result == _EXPECTED
    assert len(fake.calls) == 2
    retry = fake.calls[1]
    assert retry["model"] == _MODEL
    assert retry["temperature"] == 0
    assert retry["store"] is False
    assert retry["text"]["format"]["strict"] is True


@pytest.mark.parametrize(
    "failure",
    [
        FakeResponse("JSON이 아닌 문장"),
        FakeResponse(_VALID, status="incomplete"),
    ],
    ids=["검증_실패", "incomplete"],
)
async def test_두_번_실패하면_EXTRACTION_FAILED(failure: FakeResponse) -> None:
    """두 번 모두 실패하면 세 번째 호출 없이 ExtractionFailedError를 낸다.

    막는 사고: 무한 재시도로 비용과 시간이 늘거나, 실패한 답이 결과로 쓰이는 것.
    """
    from app.llm.client import ExtractionFailedError

    fake = FakeOpenAI(failure, failure)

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

    echoed = FakeResponse(f'{{"items": "{_INPUT}", "note": null}}')
    fake = FakeOpenAI(echoed, echoed)

    with pytest.raises(ExtractionFailedError) as error:
        await _generate(fake)

    logged = "".join(traceback.format_exception(error.value))
    for text in (str(error.value), repr(error.value), logged):
        assert _INPUT not in text
        assert _INSTRUCTIONS not in text
    # 출력만 감춘 연쇄도 객체에는 원문이 남으므로 연쇄 자체가 없어야 한다
    assert error.value.__cause__ is None
    assert error.value.__context__ is None


async def test_통신_오류는_재시도하지_않고_그대로_올린다() -> None:
    """통신 오류는 EXTRACTION_FAILED로 바꾸지 않고 이 계층에서는 다시 부르지 않고 그대로 올린다.

    이 계층의 재시도는 답의 내용이 잘못된 경우에만 한다.
    막는 사고: 네트워크 장애를 추출 실패로 잘못 알려 원인을 숨기는 것.
    """
    request = httpx.Request("POST", "https://example.invalid/v1/responses")
    failure = openai.APIConnectionError(request=request)
    fake = FakeOpenAI(failure)

    with pytest.raises(openai.APIConnectionError) as error:
        await _generate(fake)

    assert error.value is failure
    assert len(fake.calls) == 1
