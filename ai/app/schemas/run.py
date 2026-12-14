"""Spring이 AI 서버에 보내는 팀 매니저 실행 요청과 응답 스키마.

흐름: Spring(agentrun)이 트리거가 발생하면 RunRequest를 보낸다 → app/nodes/team_manager.py의
run_team_manager가 실행한다 → 끝난 이유를 RunResponse로 돌려준다.

막으려는 사고: 형식이 틀린 ID, 정해지지 않은 필드(고충 원문 등)가 그대로 통과해
다른 방에 도구가 호출되거나 원문이 프롬프트로 들어가는 것. 그래서 extra="forbid"다.
"""

from typing import Annotated, Any, Literal

from pydantic import BaseModel, ConfigDict, Field, field_validator

# 문자열로 직렬화한 BIGINT. Spring과 같은 [1-9][0-9]{0,17} (app/schemas/tools.py의 _Id와 같은 규칙)
# str 타입이라 숫자형 42나 None도 거절된다
_Id = Annotated[str, Field(pattern=r"^[1-9][0-9]{0,17}$")]

# 실행이 끝난 이유 (app/graphs/team_manager.py의 StopReason과 같은 값)
_StopReason = Literal["COMPLETED", "TOOL_BUDGET_EXCEEDED", "TOOL_RESULT_UNKNOWN"]


class RunRequest(BaseModel):
    """실행 요청. 입력 JSON은 camelCase, 파이썬 속성은 snake_case다."""

    # 개발자용 설명은 # 주석으로 쓴다. populate_by_name은 코드에서 snake_case 이름으로도
    # 만들 수 있게 한다(응답 스키마와 같은 패턴)
    model_config = ConfigDict(extra="forbid", populate_by_name=True, serialize_by_alias=True)

    # 이번 실행의 ID (Spring agent_runs). 멱등키를 만드는 재료
    run_id: _Id = Field(alias="runId")
    room_id: _Id = Field(alias="roomId")
    # 트리거 이름. 허용표(tools_for)에 있는지는 실행 함수가 검사한다
    trigger: str = Field(min_length=1)
    trigger_key: str = Field(alias="triggerKey", min_length=1)
    visibility: Literal["TEAM", "PRIVATE"]
    thread_id: str = Field(alias="threadId", min_length=1)
    # 1:1(PRIVATE) 실행일 때 제보자 ID. 팀 실행에서는 생략
    private_member_id: _Id | None = Field(default=None, alias="privateMemberId")
    # 트리거별 부가 정보. 허용 키만 쓰는 필터는 실행 함수가 맡는다
    context: dict[str, str] = Field(default_factory=dict)

    @field_validator("private_member_id", mode="before")
    @classmethod
    def _reject_explicit_null(cls, value: Any) -> Any:
        """privateMemberId는 생략만 허용한다. 명시한 null은 거절한다.

        생략하면 이 검증기는 실행되지 않고 기본값 None이 쓰인다(validate_default 꺼짐).
        """
        if value is None:
            raise ValueError("privateMemberId는 null일 수 없습니다. 생략하세요")
        return value


class RunResponse(BaseModel):
    """실행 결과. 어떤 모델·프롬프트로 돌았는지 함께 남긴다(ai.md 7절)."""

    model_config = ConfigDict(extra="forbid", populate_by_name=True, serialize_by_alias=True)

    stop_reason: _StopReason = Field(alias="stopReason")
    model_id: str = Field(alias="modelId")
    prompt_version: str = Field(alias="promptVersion")
