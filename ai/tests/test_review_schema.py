"""검토 결과 스키마(ReviewResult) 테스트. 기준은 openapi.json의 ReviewResult다.

대상 모듈은 app.schemas.review다. 검토 에이전트는 초안을 보고 통과 여부와 실패 사유를
답한다. 규칙 게시에는 검토 통과 기록이 필요하므로(CLAUDE.md 7절) 애매한 답이 통과로
읽히면 안 된다. 뒤쪽 테스트는 LLMClient.generate와 FakeOpenAI(tests/fakes.py)를 함께 쓴다.
"""

import json
from typing import Any

import pytest
from pydantic import ValidationError

from tests.fakes import FakeOpenAI, FakeResponse

_REASONS = ["REPORTER_INFERENCE", "TARGETING", "EVIDENCE_MISMATCH"]
# 통과라면서 실패 사유를 단 모순된 답
_CONTRADICTION = '{"passed": true, "failureReasons": ["TARGETING"]}'


def _parse(payload: str) -> Any:
    """모델이 답한 JSON 문자열을 검증하며 읽는다. 어긋나면 ValidationError다."""
    from app.schemas.review import ReviewResult

    return ReviewResult.model_validate_json(payload)


def _dump(result: Any) -> dict[str, Any]:
    """외부에 나가는 모양(별칭, JSON 값)으로 바꾼다."""
    return result.model_dump(mode="json", by_alias=True)


async def _review(fake: FakeOpenAI) -> Any:
    """FakeOpenAI를 주입한 LLMClient로 ReviewResult를 받아 온다."""
    from app.llm.client import LLMClient
    from app.schemas.review import ReviewResult

    client = LLMClient(client=fake, model="test-model")
    return await client.generate(
        instructions="초안을 검토한다", input="초안", output_type=ReviewResult
    )


@pytest.mark.parametrize(
    "payload",
    [
        {"passed": True, "failureReasons": []},
        {"passed": False, "failureReasons": _REASONS},
        {"passed": False, "failureReasons": ["REPORTER_INFERENCE"]},
        {"passed": False, "failureReasons": ["TARGETING"]},
        {"passed": False, "failureReasons": ["EVIDENCE_MISMATCH"]},
    ],
    ids=["통과_빈_사유", "실패_세_사유", "보고자_추정", "특정인_겨냥", "근거_불일치"],
)
def test_올바른_검토_결과는_openapi_모양_그대로_읽고_쓴다(
    payload: dict[str, Any],
) -> None:
    """통과는 빈 사유, 실패는 정해진 세 사유를 허용하고 별칭 failureReasons로 주고받는다.

    별칭(alias)은 Java의 @JsonProperty처럼 JSON 이름(failureReasons)과 코드의 필드명
    (failure_reasons)을 다르게 두는 기능이다.
    막는 사고: 정상 결과를 거절하거나, 내보낼 때 필드명이 계약과 달라지는 것.
    """
    result = _parse(json.dumps(payload))

    assert result.passed is payload["passed"]
    assert len(result.failure_reasons) == len(payload["failureReasons"])
    assert _dump(result) == payload


@pytest.mark.parametrize("reasons", [["TARGETING"], _REASONS], ids=["한_개", "세_개"])
def test_통과인데_실패_사유가_있으면_거절한다(reasons: list[str]) -> None:
    """모순된 결과는 통과로 취급하지 않는다.

    막는 사고: passed만 보고 문제 있는 초안을 게시 대상으로 넘기는 것.
    """
    with pytest.raises(ValidationError):
        _parse(json.dumps({"passed": True, "failureReasons": reasons}))


@pytest.mark.parametrize(
    "payload",
    [
        '{"passed": false, "failureReasons": ["RUDE_TONE"]}',
        '{"passed": false, "failureReasons": ["targeting"]}',
        '{"passed": false, "failureReasons": "TARGETING"}',
        '{"passed": true, "failureReasons": null}',
        '{"passed": true}',
        '{"failureReasons": []}',
        "{}",
        '{"passed": true, "failureReasons": [], "comment": "괜찮음"}',
        '{"passed": true, "failure_reasons": []}',
    ],
    ids=[
        "모르는_사유",
        "소문자_사유",
        "목록이_아님",
        "사유_null",
        "failureReasons_누락",
        "passed_누락",
        "전부_누락",
        "추가_필드",
        "별칭이_아닌_이름",
    ],
)
def test_계약에_어긋난_검토_결과는_거절한다(payload: str) -> None:
    """모르는 사유, 필드 누락, 추가 필드는 openapi ReviewResult가 아니므로 거절한다.

    막는 사고: 필드가 빠지거나 모르는 값이 있는 답을 기본값으로 메워 통과시키는 것.
    """
    with pytest.raises(ValidationError):
        _parse(payload)


@pytest.mark.parametrize(
    "passed", ['"true"', '"false"', '"yes"', "1", "0", "null"]
)
def test_passed는_불리언만_받는다(passed: str) -> None:
    """문자열이나 숫자를 불리언으로 바꿔 통과시키지 않는다(StrictBool).

    Pydantic은 기본적으로 "false"나 0 같은 값을 불리언으로 바꿔 주므로 StrictBool이 필요하다.
    막는 사고: 자동 형 변환으로 "yes"나 1이 검토 통과가 되는 것.
    """
    with pytest.raises(ValidationError):
        _parse(f'{{"passed": {passed}, "failureReasons": []}}')


async def test_strict_스키마에_별칭_failureReasons가_실린다() -> None:
    """generate에 넘기는 strict 스키마는 openapi ReviewResult의 필드와 사유 목록을 그대로 담는다.

    $ref/$defs는 JSON Schema에서 공통 정의를 따로 두고 참조하는 방식이라 따라가서 확인한다.
    막는 사고: 모델에게 다른 필드명이나 사유 목록을 알려 주어 답이 계속 거절되는 것.
    """
    fake = FakeOpenAI(FakeResponse('{"passed": true, "failureReasons": []}'))

    await _review(fake)

    output_format = fake.calls[0]["text"]["format"]
    assert output_format["strict"] is True
    schema = output_format["schema"]
    assert set(schema["properties"]) == {"passed", "failureReasons"}
    assert set(schema["required"]) == {"passed", "failureReasons"}
    assert schema["additionalProperties"] is False
    assert schema["properties"]["passed"]["type"] == "boolean"

    reasons = schema["properties"]["failureReasons"]
    assert reasons["type"] == "array"
    items = reasons["items"]
    if "$ref" in items:
        items = schema["$defs"][items["$ref"].rsplit("/", 1)[-1]]
    assert items["type"] == "string"
    assert sorted(items["enum"]) == sorted(_REASONS)


async def test_별칭_JSON_응답을_검증된_결과로_돌려준다() -> None:
    """모델이 failureReasons 키로 답하면 재시도 없이 ReviewResult로 파싱한다.

    막는 사고: 계약대로 답했는데 파싱에 실패해 재시도하거나 추출 실패가 되는 것.
    """
    payload = {"passed": False, "failureReasons": ["TARGETING", "EVIDENCE_MISMATCH"]}
    fake = FakeOpenAI(FakeResponse(json.dumps(payload)))

    result = await _review(fake)

    assert result.passed is False
    assert _dump(result) == payload
    assert len(fake.calls) == 1


async def test_모순된_응답이_반복되면_통과가_아니라_추출_실패다() -> None:
    """모순된 응답은 1회 재시도하고, 다시 모순이면 결과 없이 EXTRACTION_FAILED를 낸다.

    막는 사고: 재시도 뒤에도 모순인 답을 그냥 받아들이는 것.
    """
    from app.llm.client import ExtractionFailedError

    fake = FakeOpenAI(FakeResponse(_CONTRADICTION), FakeResponse(_CONTRADICTION))

    with pytest.raises(ExtractionFailedError):
        await _review(fake)

    assert len(fake.calls) == 2


def test_기본_model_dump도_failureReasons로_낸다() -> None:
    """by_alias를 주지 않아도 openapi ReviewResult의 필드명으로 직렬화한다.

    model_dump는 객체를 dict로, model_dump_json은 JSON 문자열로 바꾼다.
    막는 사고: 호출하는 쪽이 by_alias를 빠뜨려 failure_reasons라는 이름이 밖으로 나가는 것.
    """
    payload = {"passed": False, "failureReasons": ["TARGETING"]}

    result = _parse(json.dumps(payload))

    assert result.model_dump(mode="json") == payload
    assert json.loads(result.model_dump_json()) == payload
