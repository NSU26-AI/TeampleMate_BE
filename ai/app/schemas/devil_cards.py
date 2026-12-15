from typing import Annotated, Literal

from pydantic import AfterValidator, BaseModel, ConfigDict, Field, model_validator


def _nonblank(value: str) -> str:
    value = value.strip()
    if not value:
        raise ValueError("내용은 비어 있을 수 없습니다")
    return value


Text = Annotated[str, Field(max_length=4000), AfterValidator(_nonblank)]
Id = Annotated[str, Field(pattern=r"^[1-9][0-9]*$", max_length=19)]
Index = Annotated[int, Field(ge=0, strict=True)]


class Model(BaseModel):
    model_config = ConfigDict(
        extra="forbid", populate_by_name=True, serialize_by_alias=True
    )


class Utterance(Model):
    speaker_key: Text = Field(alias="speakerKey")
    start_ms: int = Field(alias="startMs", ge=0, strict=True)
    end_ms: int = Field(alias="endMs", ge=0, strict=True)
    text: Text

    @model_validator(mode="after")
    def valid_times(self) -> "Utterance":
        if self.end_ms <= self.start_ms:
            raise ValueError("발언 종료 시각은 시작 이후여야 합니다")
        return self


class Decision(Model):
    id: Id
    text: Text
    status: Literal["DECIDED", "DEFERRED"]
    source_utterance_indexes: list[Index] = Field(
        alias="sourceUtteranceIndexes", min_length=1
    )


class DevilCardsRequest(Model):
    decisions: list[Decision] = Field(max_length=50)
    utterances: list[Utterance] = Field(min_length=1, max_length=3000)

    @model_validator(mode="after")
    def check_references(self) -> "DevilCardsRequest":
        if any(
            a.start_ms > b.start_ms
            for a, b in zip(self.utterances, self.utterances[1:])
        ):
            raise ValueError("발언은 시작 시각 순서여야 합니다")
        if len({d.id for d in self.decisions}) != len(self.decisions):
            raise ValueError("결정 ID가 중복됩니다")
        for decision in self.decisions:
            indexes = decision.source_utterance_indexes
            if indexes != sorted(set(indexes)) or indexes[-1] >= len(self.utterances):
                raise ValueError("결정 근거 발언을 찾을 수 없습니다")
        return self


class Stance(Model):
    index: int
    stance: Literal["AGREE_ONLY", "OPPOSITION", "REASON", "OTHER"]


class DecisionAssessment(Model):
    decision_id: str = Field(alias="decisionId")
    utterances: list[Stance]
    question: Annotated[str, Field(max_length=300), AfterValidator(_nonblank)] | None


class AssessmentBatch(Model):
    decisions: list[DecisionAssessment] = Field(max_length=50)


class DevilCard(Model):
    decision_id: Id = Field(alias="decisionId")
    question: str
    source_utterance_indexes: list[Index] = Field(alias="sourceUtteranceIndexes")


class DevilCardsResponse(Model):
    cards: list[DevilCard] = Field(max_length=2)
    model_id: str = Field(alias="modelId")
    prompt_version: str = Field(alias="promptVersion")
    schema_version: int = Field(default=1, alias="schemaVersion")
