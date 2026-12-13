"""검토 에이전트의 출력 스키마. 기준은 openapi.json의 ReviewResult다.

클래스 docstring은 응답 JSON Schema의 description으로 모델에 전송된다.
"""

# 검토 에이전트: 고충에서 나온 규칙 초안을 팀에 올리기 전에 "제보자가 티 나지 않는가"
# 등을 검사하는 두 번째 AI다. 아래는 그 답의 형식이다.
# LLMClient.generate(output_type=ReviewResult)로 받는다. 검토를 실행하는 코드는 아직 없다.
#
# 주의: 이 파일의 클래스 docstring은 AI에게 전달되므로, 개발자용 설명은 # 주석으로 쓴다.

from enum import StrEnum
from typing import Self

from pydantic import BaseModel, ConfigDict, Field, StrictBool, model_validator


# StrEnum은 값이 문자열인 enum이다
#   REPORTER_INFERENCE  글을 보면 누가 말했는지 추정할 수 있다
#   TARGETING           특정 팀원을 겨냥한다
#   EVIDENCE_MISMATCH   근거 데이터와 맞지 않는다
class ReviewFailureReason(StrEnum):
    """초안이 검토를 통과하지 못한 사유."""

    REPORTER_INFERENCE = "REPORTER_INFERENCE"
    TARGETING = "TARGETING"
    EVIDENCE_MISMATCH = "EVIDENCE_MISMATCH"


# BaseModel은 검증 기능이 있는 DTO다 (Java record + Bean Validation)
class ReviewResult(BaseModel):
    """초안 검토 결과. 통과하면 실패 사유는 빈 목록이다."""

    # extra="forbid": 정의하지 않은 필드가 오면 거절
    # serialize_by_alias: JSON으로 내보낼 때 failureReasons 이름을 쓴다
    model_config = ConfigDict(extra="forbid", serialize_by_alias=True)

    # StrictBool: "yes"나 1 같은 값을 true로 바꿔 주지 않는다. 애매하면 통과시키지 않는다
    passed: StrictBool
    # Python에서는 failure_reasons, JSON에서는 failureReasons (Jackson의 @JsonProperty)
    failure_reasons: list[ReviewFailureReason] = Field(alias="failureReasons")

    # 필드 검사가 끝난 뒤 객체 전체를 보고 하는 추가 검증
    @model_validator(mode="after")
    def _reject_contradiction(self) -> Self:
        """통과인데 실패 사유가 있는 결과는 받지 않는다."""
        if self.passed and self.failure_reasons:
            raise ValueError("통과 결과에는 실패 사유가 있을 수 없습니다")
        return self
