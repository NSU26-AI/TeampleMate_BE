"""시간표 v2 읽기(눈금 위치 -> 분 계산)가 코드에서 정확히 계산되는지 고정한다.

막으려는 것: LLM이 "HH:mm"을 직접 적다가 아랫변을 정시로 반올림해 틀리던 v1 문제를 v2에서는
눈금 위치만 읽게 하고 분 계산을 코드가 하도록 바꿨다. 그 계산이 어긋나면 Spring에 틀린 시각이 간다.
LLM은 부르지 않는다(Fake 응답).
"""

import base64
import json
from io import BytesIO

import pytest
from PIL import Image
from pydantic import ValidationError

from app.llm.client import LLMClient
from app.nodes.timetable_parser import run_timetable_parse
from app.prompts import load_prompt
from app.schemas.timetable import (
    TimetableParseRequest,
    TimetableReadingClass,
    TimetableReadingResult,
    _edge_to_clock,
)
from tests.fakes import FakeGemini, text_response


@pytest.mark.parametrize(
    ("hour", "fraction", "expected"),
    [
        (9, 0.0, "09:00"),
        (12, 0.83, "12:50"),  # 눈금 칸의 5/6 지점은 :50
        (12, 0.8333, "12:50"),
        (11, 0.5, "11:30"),
        (14, 0.25, "14:15"),
        (13, 0.17, "13:10"),
        (11, 0.99, "12:00"),  # 60분이 되면 다음 정시로 올린다
        (16, 0.87, "16:50"),  # 5분 단위로 맞춘다(52분 -> 50분)
    ],
)
def test_edge_is_converted_to_clock_by_code(hour, fraction, expected):
    assert _edge_to_clock(hour, fraction) == expected


def reading(**changes):
    return {
        "title": "가상 수업",
        "dayOfWeek": 1,
        "location": None,
        "startHour": 9,
        "startFraction": 0.0,
        "heightInCells": 3.83,
        **changes,
    }


def test_reading_is_converted_to_spring_contract_shape():
    result = TimetableReadingResult.model_validate({"events": [reading()]}).to_result()
    assert result.events[0].model_dump(by_alias=True) == {
        "title": "가상 수업",
        "dayOfWeek": 1,
        "startTime": "09:00",
        "endTime": "12:50",
        "location": None,
    }


def test_non_positive_height_is_rejected_at_validation():
    # 높이가 0 이하이면 종료가 시작 이전이 된다. 검증 단계에서 막혀야 LLMClient가 형식 오류로 보고 1회 다시 부른다
    with pytest.raises(ValidationError):
        TimetableReadingResult.model_validate(
            {"events": [reading(heightInCells=0)]}
        )


def test_end_is_start_plus_height_rounded_to_five_minutes():
    # 14:15 시작 + 1.25칸(75분) = 15:30, 10:30 시작 + 0.83칸 = 11:20
    got = TimetableReadingClass.model_validate(
        reading(startHour=14, startFraction=0.25, heightInCells=1.25)
    ).to_class()
    assert (got.start_time, got.end_time) == ("14:15", "15:30")
    got = TimetableReadingClass.model_validate(
        reading(startHour=10, startFraction=0.5, heightInCells=0.83)
    ).to_class()
    assert (got.start_time, got.end_time) == ("10:30", "11:20")


def test_end_past_midnight_is_rejected():
    with pytest.raises(ValidationError):
        TimetableReadingResult.model_validate(
            {"events": [reading(startHour=23, heightInCells=2)]}
        )


def test_reading_schema_has_no_clock_string_for_llm():
    # LLM이 HH:mm을 직접 적는 필드가 스키마에 없어야 한다(분 계산은 코드)
    fields = set(TimetableReadingClass.model_json_schema()["properties"])
    assert "startTime" not in fields and "endTime" not in fields


async def test_v2_prompt_flows_through_sdk_and_returns_converted_times():
    image = BytesIO()
    Image.new("RGB", (8, 8), "white").save(image, format="PNG")
    fake = FakeGemini(text_response(json.dumps({"events": [reading()]})))
    result = await run_timetable_parse(
        LLMClient(client=fake, model="test-model"),
        TimetableParseRequest(
            mimeType="image/png", imageBase64=base64.b64encode(image.getvalue()).decode()
        ),
        prompt=load_prompt("timetable_parse", 2),
    )
    assert (result.events[0].start_time, result.events[0].end_time) == ("09:00", "12:50")
    # 모델에 보낸 응답 스키마도 눈금 위치 모양이다
    schema = fake.calls[0]["config"].response_json_schema
    assert "startHour" in json.dumps(schema)


def test_v2_prompt_uses_only_made_up_example_names():
    """프롬프트 예시에 실제 수업 이름이 들어가면 안 된다(개인정보). 예시에 쓴 이름이 '가상'으로 시작하는지만 본다.

    실제 이름을 이 테스트에 적어 두면 그 자체가 저장소에 남으므로, 이름 목록 대신 형태로 검사한다:
    프롬프트의 따옴표 예시 과목명은 모두 '가상'으로 시작해야 한다.
    """
    import re

    text = load_prompt("timetable_parse", 2).text
    quoted = re.findall(r"[\"“]([가-힣A-Za-z0-9 ]{2,20})[\"”]", text)
    course_like = [q for q in quoted if "수업" in q or "과목" in q or "강의" in q]
    assert all(q.startswith("가상") for q in course_like), course_like
