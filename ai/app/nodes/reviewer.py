"""검토 에이전트 실행 (PRD F-20, ai.md 5절).

팀 매니저 AI가 쓴 규칙 제안 초안을 팀에 올리기 전에 검사하는 두 번째 AI다.

    ReviewRequest(schemas/review.py) → run_review → LLMClient.generate → ReviewResult

검토 에이전트의 조건과 지키는 방법
    도구 없음   도구를 넘길 수 없는 generate()로 부른다
    기억 없음   그래프와 체크포인트를 쓰지 않고, 이번 요청의 내용만 새로 보낸다
    입력 제한   초안, 선택지, 팀원 닉네임, 근거 네 가지만 보낸다

이 함수는 판정만 돌려준다. 실패했을 때 다시 쓰기(최대 2회)와 게시 보류, 통과 기록 저장은
여기서 하지 않는다. 함수를 부르는 곳은 app/main.py의 검토 API(Spring이 호출)다.
"""

import json

from app.llm.client import LLMClient
from app.prompts import Prompt
from app.schemas.review import ReviewRequest, ReviewResult

# 쓰는 프롬프트 파일 번호 (prompts/review.v1.md). 지시문을 고치면 새 파일을 만들고 올린다
REVIEW_PROMPT_VERSION = 1
# 실행 기록에 남기는 출력 스키마 버전 (ai.md 7절). ReviewResult의 모양을 바꾸면 올린다
REVIEW_SCHEMA_VERSION = "review_result.v1"

# 모델에게 보내는 필드. 새 필드가 요청에 생겨도 여기에 넣지 않으면 모델에게 가지 않는다
_MODEL_INPUT_FIELDS = {"text", "options", "member_names", "evidence"}


async def run_review(
    llm: LLMClient, request: ReviewRequest, *, prompt: Prompt
) -> ReviewResult:
    """초안 하나를 검토해 통과 여부와 실패 사유를 돌려준다.

    Args:
        llm: LLM 공통 클라이언트 (temperature 0, 형식 오류 시 1회 재시도)
        request: 검증을 마친 검토 요청
        prompt: load_prompt("review", REVIEW_PROMPT_VERSION)의 결과.
            부르는 쪽이 prompt_version을 기록할 수 있게 밖에서 받는다

    Returns:
        검토 결과. passed=False면 사유 목록이 비어 있어도 실패다

    Raises:
        ExtractionFailedError: 2번 모두 형식에 맞는 답을 못 받음. 통과로 취급하면 안 된다
        Exception: 모델 호출의 통신 오류는 잡지 않고 SDK 예외 그대로 올라간다.
            메시지에 입력이 들어 있을 수 있으므로 부르는 쪽은 그대로 로그에 남기지 않는다
    """
    # 방·제안 ID는 판정에 필요 없으므로 뺀다. by_alias로 프롬프트가 설명하는 이름
    # (memberNames)을 그대로 쓴다
    payload = request.model_dump(by_alias=True, include=_MODEL_INPUT_FIELDS)
    # 초안 속 문장이 지시로 읽히지 않도록 시스템 프롬프트(instructions)에 이어 붙이지 않고
    # JSON 데이터(input)로만 보낸다. ensure_ascii=False는 한글을 \uXXXX로 바꾸지 않는다
    return await llm.generate(
        instructions=prompt.text,
        input=json.dumps(payload, ensure_ascii=False),
        output_type=ReviewResult,
    )
