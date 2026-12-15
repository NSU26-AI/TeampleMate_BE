"""할 일 세부 단계 제안의 요청·응답 스키마 (A060, 이슈 #70).

출력 모델의 클래스 docstring은 응답 JSON Schema의 description으로 모델에 전송된다.
"""

#   StepSuggestionRequest   Spring이 보내는 제안 요청
#   StepSuggestionResult    AI의 답. LLMClient.generate(output_type=StepSuggestionResult)로 받는다
#   StepSuggestionResponse  답에 어떤 모델·프롬프트로 만들었는지를 더한 응답
# 제안을 실행하는 코드는 app/nodes/step_suggester.py에 있다.
#
# 주의: 이 파일의 클래스 docstring은 AI에게 전달되므로, 개발자용 설명은 # 주석으로 쓴다.

from typing import Annotated

from pydantic import AfterValidator, BaseModel, ConfigDict, Field

# ID(문자열 BIGINT)와 공백만 있는 글을 거절하는 규칙은 검토 스키마의 것을 그대로 쓴다
from app.schemas.review import _Id, _Text


# 모델 답의 단계 문장 검사. _Text(Field(pattern=...))를 쓰면 pattern이 응답 JSON Schema에
# 실리고, 이 키워드는 Gemini의 response_json_schema 지원 목록에 없어 요청이 거절될 수 있다
# (schemas/classification.py와 같은 이유). 여기서 낸 ValueError도 형식 오류라 1회 재시도된다
def _check_step_text(value: str) -> str:
    """공백만 있는 단계를 거절한다. 받은 값은 메시지에 넣지 않는다."""
    if not value.strip():
        raise ValueError("단계 문장은 비어 있을 수 없습니다")
    return value


# 모델에게는 title과 description만 간다 (nodes/step_suggester.py). room_id는 로그용이다.
# 제목 200자 같은 업무 길이 제한은 부르는 쪽인 Spring이 확인한다
class StepSuggestionRequest(BaseModel):
    """할 일 세부 단계 제안 요청."""

    # extra="forbid": 계약에 없는 값(팀원 식별자 등)이 섞여 들어오면 거절한다
    model_config = ConfigDict(extra="forbid", serialize_by_alias=True)

    room_id: _Id = Field(alias="roomId")
    title: _Text
    description: str | None = None


# 개수 상한은 두지 않는다(문서에 없음, "3~6개"는 프롬프트의 권장). 500자 초과·중복 제거는
# Spring의 후처리가 한다
class StepSuggestionResult(BaseModel):
    """할 일 하나를 나눈 세부 단계 목록."""

    model_config = ConfigDict(extra="forbid", serialize_by_alias=True)

    step_texts: list[Annotated[str, AfterValidator(_check_step_text)]] = Field(
        alias="stepTexts", min_length=1
    )


# StepSuggestionResult를 상속해 검사를 물려받는다. 아래 두 값은 AI가 아니라 서버가 채운다
class StepSuggestionResponse(StepSuggestionResult):
    """세부 단계 목록과 제안에 쓴 모델·프롬프트 버전."""

    model_config = ConfigDict(extra="forbid", serialize_by_alias=True)

    model_id: str = Field(alias="modelId")
    prompt_version: str = Field(alias="promptVersion")  # 예: "step_suggest.v1"
