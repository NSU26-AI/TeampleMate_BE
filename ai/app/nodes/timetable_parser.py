"""시간표 이미지 읽기 노드: 이미지를 Gemini에 보내 수업 목록(TimetableParseResult)을 얻는다.

app/timetable_api.py가 부르고, 이 파일은 LLMClient만 부른다(SDK를 직접 쓰지 않는다).
프롬프트 버전에 따라 LLM이 채우는 모양이 다르다.
    v1  모델이 시작·종료 시각(HH:mm)을 직접 적는다 (정확도 비교용으로 남겨 둔다)
    v2~ 모델은 블록 윗변·아랫변의 눈금 위치만 적고, 분 계산은 코드(TimetableReadingResult)가 한다
어느 쪽이든 돌려주는 값은 같은 TimetableParseResult라 Spring 응답 계약은 바뀌지 않는다.
"""

from google.genai import types

from app.llm.client import LLMClient
from app.prompts import Prompt
from app.schemas.timetable import (
    TimetableParseRequest,
    TimetableParseResult,
    TimetableReadingResult,
)

TIMETABLE_PROMPT_VERSION = 2


class NoValidTimetableContentError(Exception):
    pass


def _reads_grid_position(prompt: Prompt) -> bool:
    """프롬프트 버전이 2 이상이면 눈금 위치를 읽는 방식이다. 예: 'timetable_parse.v2' -> True"""
    return int(prompt.prompt_version.rsplit(".v", 1)[1]) >= 2


async def run_timetable_parse(
    llm: LLMClient, request: TimetableParseRequest, *, prompt: Prompt
) -> TimetableParseResult:
    """시간표 이미지를 읽어 수업 목록을 돌려준다.

    Raises:
        NoValidTimetableContentError: 읽을 수 있는 수업이 없음
        ExtractionFailedError: 형식에 맞는 답을 재시도 후에도 못 받음 (LLMClient가 던진다)
    """
    contents = [
        types.Part.from_bytes(data=request.image_bytes(), mime_type=request.mime_type),
        types.Part.from_text(text="첨부한 시간표에서 확인 가능한 수업을 추출하세요."),
    ]
    if _reads_grid_position(prompt):
        reading = await llm.generate(
            instructions=prompt.text, input=contents, output_type=TimetableReadingResult
        )
        # 눈금 위치 -> 분 계산은 LLM이 아니라 코드가 한다
        result = reading.to_result()
    else:
        result = await llm.generate(
            instructions=prompt.text, input=contents, output_type=TimetableParseResult
        )
    if not result.events:
        raise NoValidTimetableContentError()
    return result
