"""검토 에이전트의 요청·응답 스키마. 결과의 기준은 openapi.json의 ReviewResult다.

출력 모델의 클래스 docstring은 응답 JSON Schema의 description으로 모델에 전송된다.
"""

# 검토 에이전트: 규칙 초안을 팀에 올리기 전에 "제보자가 티 나지 않는가" 등을 검사하는
# 두 번째 AI다 (PRD F-20).
#   ReviewRequest   검토해 달라는 요청
#   ReviewResult    AI의 답. LLMClient.generate(output_type=ReviewResult)로 받는다
#   ReviewResponse  답에 어떤 모델·프롬프트로 판정했는지를 더한 응답
# 검토를 실행하는 코드는 app/nodes/reviewer.py에 있다.
#
# 주의: 이 파일의 클래스 docstring은 AI에게 전달되므로, 개발자용 설명은 # 주석으로 쓴다.

from enum import StrEnum
from typing import Annotated, Self

from pydantic import BaseModel, ConfigDict, Field, StrictBool, StrictInt, model_validator


# 문자열로 직렬화한 BIGINT (CLAUDE.md 6절). "0", "01", "abc"와 숫자형 42는 거절한다.
# Annotated[타입, 규칙]은 타입에 검증 규칙을 붙여 재사용하는 문법이다 (@Pattern에 해당)
_Id = Annotated[str, Field(pattern=r"^[1-9][0-9]*$")]
# 빈 문자열이나 공백만 있는 글은 거절한다 (@NotBlank). \S는 공백이 아닌 글자 하나이고,
# pattern은 어딘가에 일치하는 곳이 있으면 통과한다. 앞뒤 공백은 지우지 않고 그대로 둔다
_Text = Annotated[str, Field(pattern=r"\S")]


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


# 검토 요청. 모델에게는 text, options, memberNames, evidence만 간다 (nodes/reviewer.py).
# 나머지 셋은 어느 방의 어느 초안(버전)을 검토했는지 가리키는 값이다.
# 빈 초안이나 근거 없는 요청을 검토해 통과 기록이 남지 않도록 여기서 거절한다.
class ReviewRequest(BaseModel):
    """규칙 제안 초안의 검토 요청."""

    # extra="forbid": 제보자 식별자처럼 계약에 없는 값이 섞여 들어오면 거절한다
    model_config = ConfigDict(extra="forbid", serialize_by_alias=True)

    room_id: _Id = Field(alias="roomId")
    proposal_id: _Id = Field(alias="proposalId")
    # StrictInt: "1" 같은 문자열을 정수로 바꿔 받지 않는다
    proposal_version: StrictInt = Field(alias="proposalVersion", ge=1)  # @Min(1)
    text: _Text
    # 투표 선택지 2~3개 (openapi ProposalDraftInput). list의 min_length는 항목 개수다
    options: list[_Text] = Field(min_length=2, max_length=3)
    # 닉네임이 없으면 특정인 지목을, 근거가 없으면 근거 불일치를 검사할 수 없다
    member_names: list[_Text] = Field(alias="memberNames", min_length=1)
    evidence: list[_Text] = Field(min_length=1)


# ReviewResult를 상속하므로 필드와 모순 검사(통과인데 사유가 있음)를 그대로 물려받는다.
# 모델에게서 받는 타입이 아니라서 ReviewResult의 스키마에는 아래 두 필드가 실리지 않는다.
# 두 값은 AI가 아니라 서버가 채운다 (ai.md 7절, 실행마다 기록).
class ReviewResponse(ReviewResult):
    """검토 결과와 판정에 쓴 모델·프롬프트 버전."""

    model_id: str = Field(alias="modelId")
    prompt_version: str = Field(alias="promptVersion")  # 예: "review.v1"
