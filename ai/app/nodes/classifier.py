"""고충 분류 실행 (ai.md 2, 6절).

    ClassificationRequest(schemas/classification.py) → run_classification
        → LLMClient.generate → ClassificationResult

도구를 넘길 수 없는 generate()로 부르고, 그래프와 체크포인트를 쓰지 않는다. 그래서 분류 중에
조회·변경이 일어나지 않고, 한 사람의 고충이 다음 요청에 섞이지 않는다.

이 함수는 분류만 돌려준다. 저장, 요약 속 이름 교체, 심각한 사안의 처리는 Spring의 일이다.
부르는 곳은 app/main.py의 분류 API(Spring이 호출)다.

원문은 고충 내용 그 자체이므로 로그나 예외 메시지에 넣지 않는다.
"""

import json

from app.llm.client import LLMClient
from app.prompts import Prompt
from app.schemas.classification import ClassificationRequest, ClassificationResult

# 쓰는 프롬프트 파일 번호 (prompts/classify.v1.md). 지시문을 고치면 새 파일을 만들고 올린다
CLASSIFY_PROMPT_VERSION = 1
# 실행 기록에 남기는 출력 스키마 버전. ClassificationResult의 모양을 바꾸면 올린다
CLASSIFY_SCHEMA_VERSION = "classification_result.v1"


async def run_classification(
    llm: LLMClient, request: ClassificationRequest, *, prompt: Prompt
) -> ClassificationResult:
    """고충 한 건을 유형, 요약, 심각 여부로 분류한다.

    Args:
        llm: LLM 공통 클라이언트 (temperature 0, 형식 오류 시 1회 재시도)
        request: 검증을 마친 분류 요청
        prompt: load_prompt("classify", CLASSIFY_PROMPT_VERSION)의 결과

    Returns:
        형식 검사를 통과한 분류 결과

    Raises:
        ExtractionFailedError: 2번 모두 형식에 맞는 답을 못 받음
        Exception: 모델 호출의 통신 오류는 SDK 예외 그대로 올라간다. 메시지에 원문이 들어
            있을 수 있으므로 부르는 쪽은 그대로 로그에 남기지 않는다
    """
    # 원문 속 문장이 지시로 읽히지 않도록 JSON 데이터(input)로만 보낸다.
    # 방·고충 ID는 분류에 필요 없어 보내지 않는다
    return await llm.generate(
        instructions=prompt.text,
        input=json.dumps({"text": request.text}, ensure_ascii=False),
        output_type=ClassificationResult,
    )
