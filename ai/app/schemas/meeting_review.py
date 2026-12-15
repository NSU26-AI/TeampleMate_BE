"""회의 화자 추정과 과거 결정 충돌 검토 요청·응답 스키마 (#102)."""

from typing import Annotated, Literal

from pydantic import AfterValidator, BaseModel, ConfigDict, Field, model_validator


def _nonblank(value: str) -> str:
    if not value.strip():
        raise ValueError("내용은 비어 있을 수 없습니다")
    return value.strip()


Text = Annotated[str, Field(max_length=4000), AfterValidator(_nonblank)]
Id = Annotated[str, Field(pattern=r"^[1-9][0-9]*$", max_length=19)]
Index = Annotated[int, Field(ge=0, strict=True)]


class Model(BaseModel):
    model_config = ConfigDict(extra="forbid", populate_by_name=True, serialize_by_alias=True)


class MemberCandidate(Model):
    member_id: Id = Field(alias="memberId")
    nickname: Text


class Utterance(Model):
    speaker_key: Text = Field(alias="speakerKey")
    text: Text


class SpeakerGuessRequest(Model):
    member_candidates: list[MemberCandidate] = Field(alias="memberCandidates", min_length=1, max_length=100)
    utterances: list[Utterance] = Field(min_length=1, max_length=3000)


class LlmSpeakerGuess(Model):
    speaker_key: Text = Field(alias="speakerKey")
    member_id: Id = Field(alias="memberId")
    source_utterance_index: Index = Field(alias="sourceUtteranceIndex")


class LlmSpeakerGuessBatch(Model):
    guesses: list[LlmSpeakerGuess] = Field(max_length=100)


class SpeakerGuess(Model):
    speaker_key: Text = Field(alias="speakerKey")
    member_id: Id | None = Field(alias="memberId")
    source_utterance_index: Index | None = Field(alias="sourceUtteranceIndex")


class SpeakerGuessResponse(Model):
    guesses: list[SpeakerGuess]


class CurrentDecision(Model):
    id: Id
    text: Text


class MemoryDecision(Model):
    # Spring의 현재 A096 MemoryHit 계약에는 roomId가 없다. 값이 오면 교차 검증하고,
    # 생략되면 roomId로 이미 격리한 A096 검색 결과라는 내부 호출자 계약을 따른다.
    room_id: Id | None = Field(default=None, alias="roomId")
    meeting_id: Id = Field(alias="meetingId")
    source_id: Id = Field(alias="sourceId")
    source_type: Literal["DECISION", "UTTERANCE"] = Field(alias="sourceType")
    text: Text
    version: int = Field(ge=1)


class ConflictReviewRequest(Model):
    room_id: Id = Field(alias="roomId")
    current_meeting_id: Id = Field(alias="currentMeetingId")
    decisions: list[CurrentDecision] = Field(min_length=1, max_length=50)
    memory_hits: list[MemoryDecision] = Field(alias="memoryHits", max_length=100)

    @model_validator(mode="after")
    def unique_decision_ids(self):
        if len({item.id for item in self.decisions}) != len(self.decisions):
            raise ValueError("현재 결정 ID가 중복되었습니다")
        return self


class LlmConflict(Model):
    current_decision_id: Id = Field(alias="currentDecisionId")
    previous_decision_id: Id = Field(alias="previousDecisionId")
    quote: Text
    reason: Text


class LlmConflictBatch(Model):
    conflicts: list[LlmConflict] = Field(max_length=50)


class DecisionConflict(Model):
    current_decision_id: Id = Field(alias="currentDecisionId")
    previous_decision_id: Id = Field(alias="previousDecisionId")
    quote: Text
    reason: Text


class ConflictReviewResponse(Model):
    conflicts: list[DecisionConflict]
