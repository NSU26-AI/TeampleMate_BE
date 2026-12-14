"""고충 분류의 요청·응답 스키마.

출력 모델의 클래스 docstring은 응답 JSON Schema의 description으로 모델에 전송된다.
"""

#   ClassificationRequest   Spring이 보내는 분류 요청
#   ClassificationResult    AI의 답. LLMClient.generate(output_type=ClassificationResult)로 받는다
#   ClassificationResponse  답에 어떤 모델·프롬프트로 분류했는지를 더한 응답
# 분류를 실행하는 코드는 app/nodes/classifier.py에 있다.
#
# 주의: 이 파일의 클래스 docstring은 AI에게 전달되므로, 개발자용 설명은 # 주석으로 쓴다.

from enum import StrEnum
from typing import Annotated

from pydantic import AfterValidator, BaseModel, ConfigDict, Field, StrictBool

# ID(문자열 BIGINT)와 공백만 있는 글을 거절하는 규칙은 검토 스키마의 것을 그대로 쓴다
from app.schemas.review import _Id, _Text


# 값은 DB의 complaints.category 제약, Spring의 ComplaintCategory와 같아야 한다
class ComplaintCategory(StrEnum):
    """고충의 유형."""

    ATTENDANCE = "ATTENDANCE"
    DELAY = "DELAY"
    WORKLOAD = "WORKLOAD"
    NO_RESPONSE = "NO_RESPONSE"
    UNVERIFIABLE = "UNVERIFIABLE"


# Field(max_length=...)나 pattern으로 적으면 응답 JSON Schema에 실린다. 그 키워드들은 Gemini의
# response_json_schema 지원 목록에 없어 요청이 거절될 수 있으므로, 스키마에 나타나지 않는
# 검사 함수로 확인한다. 여기서 낸 ValueError도 형식 오류라 1회 재시도 후 422가 된다
def _check_summary(value: str) -> str:
    """요약이 공백만이거나 100자를 넘으면 거절한다. 받은 값은 메시지에 넣지 않는다."""
    # 길이 상한은 원문을 그대로 옮겨 적은 요약이 저장되는 것도 막는다
    if not value.strip() or len(value) > 100:
        raise ValueError("요약은 1~100자여야 합니다")
    return value


class ClassificationResult(BaseModel):
    """고충 한 건의 분류 결과."""

    # extra="forbid": 정의하지 않은 필드가 오면 거절
    model_config = ConfigDict(extra="forbid")

    category: ComplaintCategory
    summary: Annotated[str, AfterValidator(_check_summary)]
    # StrictBool: "yes"나 1을 바꿔 받지 않는다. 기본값도 두지 않아 빠뜨리면 실패한다
    serious: StrictBool


# 모델에게는 text만 간다 (nodes/classifier.py). 두 ID는 로그에서 어느 고충인지 가리키는 값이다
class ClassificationRequest(BaseModel):
    """고충 분류 요청."""

    # extra="forbid": 제보자 식별자처럼 계약에 없는 값이 섞여 들어오면 거절한다
    model_config = ConfigDict(extra="forbid", serialize_by_alias=True)

    room_id: _Id = Field(alias="roomId")
    complaint_id: _Id = Field(alias="complaintId")
    text: _Text


# ClassificationResult를 상속해 검사를 물려받는다. 아래 두 값은 AI가 아니라 서버가 채운다
class ClassificationResponse(ClassificationResult):
    """분류 결과와 분류에 쓴 모델·프롬프트 버전."""

    model_config = ConfigDict(extra="forbid", serialize_by_alias=True)

    model_id: str = Field(alias="modelId")
    prompt_version: str = Field(alias="promptVersion")  # 예: "classify.v1"
