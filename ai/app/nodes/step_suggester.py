"""할 일 세부 단계 제안 실행 (A060, 이슈 #70).

    StepSuggestionRequest(schemas/step_suggestion.py) → run_step_suggestion
        → LLMClient.generate → StepSuggestionResult

도구를 넘길 수 없는 generate()로 부르고, 그래프와 체크포인트를 쓰지 않는다. 그래서 제안 중에
조회·변경이 일어나지 않는다.

이 함수는 제안만 돌려준다. 저장은 사람이 확인한 뒤 Spring의 A056(생성)·A061(단계 교체)이 한다.
부르는 곳은 app/main.py의 단계 제안 API(Spring이 호출)다.

제목·설명·단계 문장은 로그나 예외 메시지에 넣지 않는다.
"""

import json

from app.llm.client import LLMClient
from app.prompts import Prompt
from app.schemas.step_suggestion import StepSuggestionRequest, StepSuggestionResult

# 쓰는 프롬프트 파일 번호 (prompts/step_suggest.v1.md). 지시문을 고치면 새 파일을 만들고 올린다
STEP_SUGGEST_PROMPT_VERSION = 1
# 실행 기록에 남기는 출력 스키마 버전. StepSuggestionResult의 모양을 바꾸면 올린다
STEP_SUGGEST_SCHEMA_VERSION = "step_suggestion_result.v1"


async def run_step_suggestion(
    llm: LLMClient, request: StepSuggestionRequest, *, prompt: Prompt
) -> StepSuggestionResult:
    """할 일의 제목·설명으로 체크리스트 단계 문장을 제안받는다.

    Args:
        llm: LLM 공통 클라이언트 (temperature 0, 형식 오류 시 1회 재시도)
        request: 검증을 마친 제안 요청
        prompt: load_prompt("step_suggest", STEP_SUGGEST_PROMPT_VERSION)의 결과

    Returns:
        형식 검사를 통과한 단계 목록 (1개 이상)

    Raises:
        ExtractionFailedError: 2번 모두 형식에 맞는 답을 못 받음
        Exception: 모델 호출의 통신 오류는 SDK 예외 그대로 올라간다. 메시지에 입력이 들어
            있을 수 있으므로 부르는 쪽은 그대로 로그에 남기지 않는다
    """
    # 제목·설명 속 문장이 지시로 읽히지 않도록 JSON 데이터(input)로만 보낸다.
    # 방 ID는 제안에 필요 없어 보내지 않는다
    return await llm.generate(
        instructions=prompt.text,
        input=json.dumps(
            {"title": request.title, "description": request.description},
            ensure_ascii=False,
        ),
        output_type=StepSuggestionResult,
    )
