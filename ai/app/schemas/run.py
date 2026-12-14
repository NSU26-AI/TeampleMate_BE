"""Spring이 AI 서버에 보내는 팀 매니저 실행 요청과 응답 스키마.

흐름: Spring(agentrun)이 트리거가 발생하면 RunRequest를 보낸다 → app/nodes/team_manager.py의
run_team_manager가 실행한다 → 끝난 이유를 RunResponse로 돌려준다.

막으려는 사고: 형식이 틀린 ID, 정해지지 않은 필드(고충 원문 등)가 그대로 통과해
다른 방에 도구가 호출되거나 원문이 프롬프트로 들어가는 것. 그래서 extra="forbid"다.
"""

from typing import Annotated, Literal, Self

from pydantic import BaseModel, ConfigDict, Field, model_validator

from app.graphs.team_manager import StopReason
from app.graphs.thread import complaint_thread_id

# 문자열로 직렬화한 BIGINT. Spring과 같은 [1-9][0-9]{0,17} (app/schemas/tools.py의 _Id와 같은 규칙)
# str 타입이라 숫자형 42나 None도 거절된다
_Id = Annotated[str, Field(pattern=r"^[1-9][0-9]{0,17}$")]

# 트리거 키: 같은 트리거를 구분하는 짧은 문자열(예: reply:55). 허용 문자와 길이를 제한한다
_TriggerKey = Annotated[str, Field(pattern=r"^[A-Za-z0-9:_.\-]{1,150}$")]
# thread_id: graphs/thread.py의 형식. room:{id}, room:{id}:private:{memberId},
# 고충 처리 실행은 room:{id}:private:{memberId}:complaint:{complaintId}
# (방 소속 여부는 start_run이 belongs_to_room으로 다시 확인한다)
_ThreadId = Annotated[
    str,
    Field(pattern=r"^room:[1-9][0-9]{0,17}"
                  r"(:private:[1-9][0-9]{0,17}(:complaint:[1-9][0-9]{0,17})?)?$"),
]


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
    trigger_key: _TriggerKey = Field(alias="triggerKey")
    visibility: Literal["TEAM", "PRIVATE"]
    thread_id: _ThreadId = Field(alias="threadId")
    # 1:1(PRIVATE) 실행일 때 제보자 ID. 팀 실행에서는 생략
    private_member_id: _Id | None = Field(default=None, alias="privateMemberId")
    # 트리거별 부가 정보. 허용 키만 쓰는 필터는 실행 함수가 맡는다
    context: dict[str, str] = Field(default_factory=dict)

    @model_validator(mode="after")
    def _check_private_member(self) -> Self:
        """visibility, privateMemberId, threadId의 일관성을 맞춘다.

        Spring은 TEAM 실행에 "privateMemberId": null을 명시해 보낸다(null과 생략은 같다).
        PRIVATE이면 제보자 ID가 필수이고, TEAM인데 값이 있으면 다른 사람의 1:1 대화로
        섞일 수 있으므로 거절한다.

        고충 처리 실행(COMPLAINT_BATCH)은 PRIVATE만 되고, context.complaintId와 그 고충의
        thread가 맞아야 한다. 다른 트리거는 고충 thread를 쓸 수 없다. 오류 메시지에는
        context 값을 넣지 않는다(CLAUDE.md 7절).
        """
        if self.visibility == "PRIVATE" and self.private_member_id is None:
            raise ValueError("PRIVATE 실행에는 privateMemberId가 필요합니다")
        if self.visibility == "TEAM" and self.private_member_id is not None:
            raise ValueError("TEAM 실행에는 privateMemberId를 줄 수 없습니다")
        # thread와 공개 범위가 어긋나면 팀 실행이 1:1 체크포인트를 읽거나, 1:1 실행이 다른
        # 제보자의 thread로 갈 수 있다. Spring AgentRunService.claim이 만드는 규칙과 같다
        if self.trigger == "COMPLAINT_BATCH":
            if self.visibility != "PRIVATE":
                raise ValueError("COMPLAINT_BATCH 실행은 PRIVATE이어야 합니다")
            # complaintId가 없으면 빈 문자열이 되어 complaint_thread_id가 ValueError를 낸다
            expected = complaint_thread_id(
                self.room_id, self.private_member_id, self.context.get("complaintId", "")
            )
        elif self.visibility == "PRIVATE":
            expected = f"room:{self.room_id}:private:{self.private_member_id}"
        else:
            expected = f"room:{self.room_id}"
        if self.thread_id != expected:
            raise ValueError("threadId가 roomId, visibility, privateMemberId와 맞지 않습니다")
        return self


class RunResponse(BaseModel):
    """실행 결과. 어떤 모델·프롬프트로 돌았는지 함께 남긴다(ai.md 7절)."""

    model_config = ConfigDict(extra="forbid", populate_by_name=True, serialize_by_alias=True)

    stop_reason: StopReason = Field(alias="stopReason")
    model_id: str = Field(alias="modelId")
    prompt_version: str = Field(alias="promptVersion")
