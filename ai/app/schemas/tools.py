"""팀 매니저 도구의 인자 모델 15개(고충 3개, 회의 2개, 방 상태·회의 제안 2개 포함).

각 모델은 Spring 도구 요청 DTO(/internal/v1/tools/{name})와 필드 이름·제약이 같다.
재배분 투표만 모델에게는 vote 겹 없이 보여 주고, 직렬화할 때 Spring 모양으로 감싼다.
고충 처리 도구 3개는 모델이 채우는 문장만 받는다. 대상 ID와 판정은 app/tools/complaint.py와
Spring이 정한다.
클래스 docstring은 모델에게 전달되므로 "언제 쓰는지, 무엇을 넣는지"만 쓴다.
"""

# 개발자용 설명은 이 # 주석에 쓴다 (docstring과 Field(description)은 LLM 스키마에 실린다).
# 이 파일의 ValueError 메시지는 도구 오류 결과로 모델에게 돌아간다. 입력값을 넣지 않는다.
#
# 파일의 역할: app/tools/registry.py가 ToolSpec.args_model로 이 모델들을 등록한다.
#   - LLM이 고른 도구 인자는 이 모델로 검증한 뒤 Spring에 보낸다(검증 실패는 도구 오류로 돌려준다).
#   - runId·roomId 필드는 일부러 없다. SpringToolClient가 실행 컨텍스트에서 채운다
#     (모델이 지어내면 다른 방·다른 실행에 쓰기가 갈 수 있다).
#   - 점수·위험도 같은 숫자 필드도 없다. 숫자는 Spring이 계산한다(CLAUDE.md 7절).
#   - 모든 모델은 extra="forbid"다. Spring이 정의되지 않은 필드를 400으로 거절하므로
#     AI 쪽에서 먼저 막는다.
#   - alias는 Spring JSON의 camelCase 이름이다. 직렬화는 model_dump(by_alias=True,
#     exclude_none=True)로 한다(값이 없는 선택 필드는 키를 아예 빼야 한다).

from enum import StrEnum
from typing import Annotated, Any, Self

from pydantic import (
    AwareDatetime,
    BaseModel,
    BeforeValidator,
    ConfigDict,
    Field,
    SerializerFunctionWrapHandler,
    field_validator,
    model_serializer,
    model_validator,
)

# 문자열로 직렬화한 BIGINT. Spring의 [1-9][0-9]{0,17}과 같다(1~18자리, 0 시작 금지).
# Annotated[타입, 규칙]은 타입에 검증 규칙을 붙여 재사용하는 문법이다(Java의 @Pattern).
# str 타입이라 숫자형 42나 None도 거절된다.
_Id = Annotated[str, Field(pattern=r"^[1-9][0-9]{0,17}$")]
# 공백만 있는 글을 거절한다(@NotBlank). \S는 공백이 아닌 글자 하나다.
_Text = Annotated[str, Field(pattern=r"\S")]
# 단계 문구 한 줄: 1~500자(Spring MAX_STEP_TEXT_LENGTH)
_StepText = Annotated[str, Field(min_length=1, max_length=500)]
# 판단 기록용 짧은 이유(선택). 모든 도구가 같은 필드를 가진다
_ReasonSummary = Annotated[
    str | None,
    Field(default=None, alias="reasonSummary", max_length=500,
          description="이 도구를 고른 이유를 한두 문장으로 적는다(선택)."),
]

# 인자 모델 공통 설정: 정의하지 않은 필드를 거절하고, JSON으로 내보낼 때 camelCase를 쓴다
_CONFIG = ConfigDict(extra="forbid", serialize_by_alias=True)


def _require_iso_string(value: object) -> object:
    """시각은 문자열만 받는다. 정수(unix time)는 pydantic이 시각으로 바꿔 받으므로 먼저 막는다."""
    if not isinstance(value, str):
        raise ValueError("시각은 offset을 포함한 ISO 8601 문자열이어야 합니다")
    return value


# BeforeValidator는 pydantic의 기본 변환보다 먼저 실행된다. 문자열이면 그대로 넘기고
# AwareDatetime이 offset 없는 값("2026-12-17T18:00:00", 날짜만)을 거절한다
_AwareTime = Annotated[AwareDatetime, BeforeValidator(_require_iso_string)]


class _ToolArgs(BaseModel):
    # 모든 도구 인자 모델이 물려받는 부모. docstring을 두지 않아 모델에게 보낼 설명이 없다
    model_config = _CONFIG

    reason_summary: _ReasonSummary


class ListRiskyTasksArgs(_ToolArgs):
    """마감이 가깝거나 진행이 막힌 위험 할 일 목록을 조회한다. 필수 값은 없다."""


class GetTaskDetailArgs(_ToolArgs):
    """할 일 하나의 상세(담당자, 마감, 단계, 진행 상태)를 조회한다."""

    task_id: _Id = Field(alias="taskId", description="조회할 할 일의 ID")


class GetMemberWorkloadArgs(_ToolArgs):
    """방 팀원들의 현재 업무량과 남은 가용 시간을 조회한다. 필수 값은 없다."""


class RankAssigneesArgs(_ToolArgs):
    """할 일 하나의 담당 후보를 Spring이 계산한 점수 순서로 조회한다."""

    task_id: _Id = Field(alias="taskId", description="후보를 볼 할 일의 ID")


class MessageKind(StrEnum):
    """보내는 메시지의 종류."""

    FOLLOWUP = "FOLLOWUP"
    SUMMARY = "SUMMARY"


class SendMessageArgs(_ToolArgs):
    """팀 대화에 메시지를 보낸다.

    kind가 FOLLOWUP이면 특정 팀원에게 할 일 진행을 묻는 질문이며 memberId와 taskId가 필수다.
    kind가 SUMMARY이면 팀 전체에 알리는 요약이며 memberId와 taskId를 넣지 않는다.
    특정 팀원을 탓하는 말투는 쓰지 않는다.
    """

    kind: MessageKind = Field(description="FOLLOWUP(개인 질문) 또는 SUMMARY(팀 요약)")
    text: _Text = Field(description="보낼 문장. 비워 둘 수 없다.")
    member_id: _Id | None = Field(
        default=None, alias="memberId", description="FOLLOWUP에서 질문받을 팀원 ID")
    task_id: _Id | None = Field(
        default=None, alias="taskId", description="FOLLOWUP에서 묻는 할 일 ID")

    @model_validator(mode="after")
    def _check_kind_combination(self) -> Self:
        # Spring의 requireValidCombination과 같다: FOLLOWUP은 둘 다 필수, SUMMARY는 둘 다 금지
        both = self.member_id is not None and self.task_id is not None
        neither = self.member_id is None and self.task_id is None
        if self.kind == MessageKind.FOLLOWUP and not both:
            raise ValueError("FOLLOWUP에는 memberId와 taskId가 모두 필요합니다")
        if self.kind == MessageKind.SUMMARY and not neither:
            raise ValueError("SUMMARY에는 memberId와 taskId를 넣지 않습니다")
        return self


class ReplyClassification(StrEnum):
    """팀원 답장의 분류."""

    DONE = "DONE"
    PROGRESS = "PROGRESS"
    BLOCKED = "BLOCKED"
    CANNOT = "CANNOT"


class SaveReplyClassArgs(_ToolArgs):
    """팀원의 답장을 분류해 저장한다.

    DONE은 끝냈다, PROGRESS는 진행 중이다, BLOCKED는 다른 사람이나 일에 막혔다,
    CANNOT은 할 수 없다는 뜻이다. connectedMemberId는 BLOCKED일 때 도움을 요청할 팀원이 있으면만 넣는다.
    """

    reply_message_id: _Id = Field(alias="replyMessageId", description="분류할 답장 메시지 ID")
    classification: ReplyClassification
    connected_member_id: _Id | None = Field(
        default=None, alias="connectedMemberId",
        description="BLOCKED일 때 도움을 요청할 팀원 ID(rank_assignees 결과의 memberId, 현재 담당자 제외)")

    @model_validator(mode="after")
    def _check_connected_member(self) -> Self:
        # connectedMemberId는 BLOCKED에서만 의미가 있다
        if (self.connected_member_id is not None
                and self.classification != ReplyClassification.BLOCKED):
            raise ValueError("connectedMemberId는 BLOCKED일 때만 넣을 수 있습니다")
        return self


class ProposeAssigneeArgs(_ToolArgs):
    """할 일의 새 담당자를 후보에게 제안한다. 수락하면 담당이 바뀐다."""

    task_id: _Id = Field(alias="taskId", description="담당을 제안할 할 일 ID")
    member_id: _Id = Field(alias="memberId", description="제안받을 팀원 ID")
    # 후보에게 보여 주는 이유 문장이다(PRD F-10). 점수 숫자는 넣지 않는다
    reason: _Text = Field(description="후보에게 보여 줄 제안 이유 문장. 점수 숫자는 쓰지 않는다.")


class ReassignAction(StrEnum):
    """재배분 선택지의 종류. 규칙 투표용 ADOPT_RULE은 여기에 없다."""

    POSTPONE = "POSTPONE"
    HANDOVER = "HANDOVER"
    REDUCE_SCOPE = "REDUCE_SCOPE"


# action별 필드 안내. JSON Schema의 required로는 "action에 따라 필수"를 표현하지 못해 설명에 적는다.
# 선택 필드가 모두 nullable로 보여 모델이 빈 칸을 "null" 문자열로 채운 적이 있다(#34)
def _only_for(action: str, meaning: str) -> str:
    return (f"{meaning}. action이 {action}이면 필수다. 다른 action에서는 키 자체를 생략한다. "
            '해당이 없다고 null이나 "null" 문자열을 넣지 않는다.')


class ReassignVoteOption(BaseModel):
    """재배분 투표의 선택지 하나. action에 따라 넣는 필드가 다르다.

    POSTPONE(마감 연장): label, action, newDueAt
    HANDOVER(담당 변경): label, action, targetMemberId
    REDUCE_SCOPE(범위 축소): label, action, remainingStepIds와 newStepTexts를 모두
    위에 없는 필드는 키 자체를 생략한다. null이나 "null" 문자열로 채우지 않는다.
    """

    model_config = _CONFIG

    label: _Text = Field(description="투표 화면에 보일 선택지 이름")
    action: ReassignAction
    new_due_at: _AwareTime | None = Field(
        default=None, alias="newDueAt",
        description=_only_for("POSTPONE", "새 마감. 시간대 offset을 포함한 ISO 8601"))
    target_member_id: _Id | None = Field(
        default=None, alias="targetMemberId",
        description=_only_for("HANDOVER", "넘겨받을 팀원 ID(rank_assignees 결과의 memberId)"))
    remaining_step_ids: list[_Id] | None = Field(
        default=None, alias="remainingStepIds", min_length=1,
        description=_only_for(
            "REDUCE_SCOPE", "이 할 일에 남길 단계 ID 목록(get_task_detail 결과의 단계 ID, 1개 이상)"))
    new_step_texts: list[_StepText] | None = Field(
        default=None, alias="newStepTexts", min_length=1,
        description=_only_for(
            "REDUCE_SCOPE", "따로 떼어 낼 새 단계 문구 목록(1개 이상, 각 1~500자)"))

    @model_validator(mode="after")
    def _check_action_fields(self) -> Self:
        # action마다 필요한 필드 묶음을 정하고, 필요한 것은 모두 있고 나머지는 없어야 한다
        present = {
            "newDueAt": self.new_due_at is not None,
            "targetMemberId": self.target_member_id is not None,
            "remainingStepIds": self.remaining_step_ids is not None,
            "newStepTexts": self.new_step_texts is not None,
        }
        required = {
            ReassignAction.POSTPONE: {"newDueAt"},
            ReassignAction.HANDOVER: {"targetMemberId"},
            ReassignAction.REDUCE_SCOPE: {"remainingStepIds", "newStepTexts"},
        }[self.action]
        given = {k for k, v in present.items() if v}
        if given != required:
            # 이 메시지는 모델에게 되돌아간다. 우리가 정한 필드 이름만 쓰고 입력값은 넣지 않는다
            message = f"{self.action.value}의 필드 조합이 틀렸습니다."
            if required - given:
                message += f" 빠진 필드: {', '.join(sorted(required - given))}."
            if given - required:
                message += f" 빼야 할 필드: {', '.join(sorted(given - required))}(키 자체를 생략)."
            raise ValueError(message)
        return self


# Spring 본문(ReassignVoteRequest)은 taskId·closesAt·options를 vote 안에 받지만, 모델에게는 한 겹으로
# 보여 준다. 실모델이 vote 겹을 빠뜨려 거절이 반복됐다(#34). 감싸기는 _wrap_in_vote가 직렬화 때 한다.
# 아래 docstring과 Field(description)은 모델에게 전달된다.
class CreateReassignVoteArgs(_ToolArgs):
    """위험한 할 일을 어떻게 할지 팀이 정하도록 재배분 투표를 만든다.

    선택지는 POSTPONE, HANDOVER, REDUCE_SCOPE를 각 1개씩 정확히 3개 넣는다.
    특정 팀원을 탓하는 문구는 선택지 이름에 쓰지 않는다.
    """

    task_id: _Id = Field(alias="taskId", description="재배분할 할 일 ID")
    closes_at: _AwareTime = Field(
        alias="closesAt", description="투표 마감 시각. 시간대 offset을 포함한 ISO 8601")
    options: list[ReassignVoteOption] = Field(
        min_length=3, max_length=3,
        description="투표 선택지. POSTPONE, HANDOVER, REDUCE_SCOPE를 각 1개씩 정확히 3개")

    # 필드 검사기라서 오류 경로가 options로 잡힌다(모델이 어디를 고칠지 알 수 있다)
    @field_validator("options")
    @classmethod
    def _check_three_distinct_actions(
            cls, options: list[ReassignVoteOption]) -> list[ReassignVoteOption]:
        # Spring ReassignVotePort.Options와 같다: 세 종류가 각 1개씩이 아니면 400이라
        # AI에서 먼저 거절해 쓰기 한도(3회)를 낭비하지 않는다
        if {o.action for o in options} != set(ReassignAction):
            raise ValueError("options는 POSTPONE, HANDOVER, REDUCE_SCOPE를 각 1개씩 포함해야 합니다")
        return options

    # mode="wrap"은 Pydantic의 기본 직렬화 결과(handler)를 받아 모양만 바꾼다.
    # model_dump 때만 쓰이고, 모델에게 보내는 JSON Schema와 입력 검증에는 영향이 없다
    @model_serializer(mode="wrap")
    def _wrap_in_vote(self, handler: SerializerFunctionWrapHandler) -> dict[str, Any]:
        """Spring 본문 모양으로 바꾼다. reasonSummary만 최상위에 남기고 나머지를 vote에 담는다."""
        vote = handler(self)
        # 값이 없으면 handler 결과에 키가 없으므로(exclude_none) 그대로 빠진다
        reason = {key: vote.pop(key) for key in ("reasonSummary",) if key in vote}
        return {"vote": vote, **reason}


# ---------- 고충 처리 도구 (COMPLAINT_BATCH, #51) ----------
# 세 모델 모두 runId, complaintId, 수신자, 근거, 판정, 게시할 제안 필드가 일부러 없다.
# 모델이 고르면 남의 고충에 답하거나 검토·승인받지 않은 문구를 게시할 수 있기 때문이다.
# 고충과 제안은 ComplaintExecute가 실행 문맥에서 채우고, 수신자와 근거는 Spring이 정한다.


class ReviewProposalArgs(_ToolArgs):
    """팀 규칙 문구와 투표 선택지를 내고 독립 검토를 받는다.

    문구와 선택지에는 팀원 이름, 말한 사람, 감정 표현, 특정인을 떠올리게 하는 말을 넣지 않는다.
    """

    text: _Text = Field(description="팀 전체에 적용할 규칙 문구 하나")
    # Spring ProposalDraftRequest의 @Size(min=2, max=3), List<@NotBlank String>과 같다
    options: list[_Text] = Field(
        min_length=2, max_length=3, description="투표 선택지 2~3개")


class SendPrivateMessageArgs(_ToolArgs):
    """고충을 말한 본인에게만 1:1 답장을 보낸다. 받는 사람은 정해져 있어 넣지 않는다."""

    text: _Text = Field(description="본인에게 보낼 문장. 비워 둘 수 없다.")


class CreateRuleVoteArgs(_ToolArgs):
    """승인된 팀 규칙 제안으로 투표를 연다. 어느 제안인지는 정해져 있어 넣지 않는다."""


# ---------- 회의 도구 (A096·A097, #91) ----------
# 등록부에는 올라 있지만 어떤 트리거에도 아직 허용되지 않았다(트리거 결정은 이슈 #66).
# roomId·runId는 SpringToolClient가 채우므로 여기에 없다.


class GetAttendanceStatsArgs(_ToolArgs):
    """기간 안 회의의 지각·미체크 출석 통계를 조회한다. 멤버별 수치는 돌아오지 않는다."""

    # Python 예약어 from은 필드 이름으로 못 쓰므로 from_로 두고 alias "from"으로 받고 내보낸다
    # (Spring 요청 본문 키는 from, to). populate_by_name은 켜지 않아 alias만 허용한다
    from_: _AwareTime = Field(
        alias="from", description="조회 시작 시각. 시간대 offset을 포함한 ISO 8601")
    to: _AwareTime = Field(description="조회 끝 시각. 시간대 offset을 포함한 ISO 8601")


class SearchMemoryArgs(_ToolArgs):
    """지난 회의에서 확정된 결정과 그 근거 발언을 검색한다."""

    query: str = Field(min_length=1, description="찾을 내용을 적은 검색 문장")
    limit: int | None = Field(
        default=None, ge=1, le=10, description="가져올 결과 수(1~10, 생략하면 5)")


# ---------- 방 상태·회의 제안 도구 (A090·A103, #113) ----------
# 등록부에는 올라 있지만 어떤 트리거에도 허용되지 않았다(프롬프트·허용 목록을 바꾸면
# ai-eval 재검증이 필요해 트리거 결정은 따로 한다). roomId·runId는 SpringToolClient가 채운다.

# 회의 안건 한 줄: 공백만 있는 글 거절, 최대 100자(Spring 안건 항목 제한과 같다)
_AgendaItem = Annotated[str, Field(pattern=r"\S", max_length=100)]


class GetRoomStatusArgs(_ToolArgs):
    """방의 현재 상태(진행 단계, 데모 시각 등)를 조회한다. 필수 값은 없다."""


class ProposeMeetingArgs(_ToolArgs):
    """팀에 회의를 열자고 제안한다. 제안 이유와 안건 목록을 넣는다."""

    # Spring 요청의 reason(최대 500자, 공백 불가)과 agendaItems(최대 10개, 각 최대 100자)와 같다
    reason: _Text = Field(max_length=500, description="회의를 제안하는 이유 문장. 비워 둘 수 없다.")
    agenda_items: list[_AgendaItem] = Field(
        alias="agendaItems", max_length=10,
        description="회의 안건 목록(최대 10개, 각 항목 100자 이내). 없으면 빈 목록")
