from google.genai import types

from app.llm.client import LLMClient
from app.prompts import Prompt
from app.schemas.timetable import TimetableParseRequest, TimetableParseResult

TIMETABLE_PROMPT_VERSION = 1


class NoValidTimetableContentError(Exception):
    pass


async def run_timetable_parse(
    llm: LLMClient, request: TimetableParseRequest, *, prompt: Prompt
) -> TimetableParseResult:
    result = await llm.generate(
        instructions=prompt.text,
        input=[
            types.Part.from_bytes(
                data=request.image_bytes(), mime_type=request.mime_type
            ),
            types.Part.from_text(
                text="첨부한 시간표에서 확인 가능한 수업을 추출하세요."
            ),
        ],
        output_type=TimetableParseResult,
    )
    if not result.events:
        raise NoValidTimetableContentError()
    return result
