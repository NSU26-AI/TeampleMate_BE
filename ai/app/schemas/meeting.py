"""회의 녹음 전사·회의록 추출의 요청·응답 스키마 (이슈 #81).

    POST /internal/v1/meetings/transcribe   TranscribeRequest → TranscribeResponse
    POST /internal/v1/meetings/extract      ExtractRequest    → ExtractResponse

흐름은 두 단계다. 전사(nodes/meeting_transcribe.py)가 발언 목록을 만들고, Spring이 그것을
저장해 사용자에게 보여 준 뒤, 추출(nodes/meeting_extract.py)이 발언 목록에서 요약·결정·
할 일 후보를 뽑는다. 두 API는 서로 상태를 공유하지 않는다.

LLM이 채우는 모델(Llm*)과 Spring에 돌려주는 모델(Decision 등)을 나눈 이유는 두 가지다.
  - candidateKey 같은 식별자는 LLM이 아니라 코드가 정한다(같은 입력이면 같은 값).
  - LLM의 답은 근거 인덱스·담당자·마감을 코드가 다시 검사한 뒤에야 응답이 된다.

주의: 이 파일의 클래스 docstring은 LLM 출력 모델에서 AI에게 전달되므로, 개발자용 설명은
# 주석으로 쓴다. 필드 검사에 pattern을 쓰면 Gemini의 response_json_schema가 거절할 수 있어
LLM 출력 모델에는 쓰지 않는다(schemas/step_suggestion.py와 같은 이유).
"""

from enum import StrEnum
from typing import Annotated

from pydantic import AfterValidator, BaseModel, ConfigDict, Field, model_validator


def _not_blank(value: str) -> str:
    """공백만 있는 글을 거절한다. 받은 값은 메시지에 넣지 않는다."""
    if not value.strip():
        raise ValueError("빈 글은 받을 수 없습니다")
    return value


_NonBlank = Annotated[str, AfterValidator(_not_blank)]

# 한 번에 추출할 수 있는 발언 수의 상한. 1시간 회의가 수백~천 단위라 여유를 둔 값이다
MAX_UTTERANCES = 3000


class _Model(BaseModel):
    """모든 모델의 공통 설정. 정의하지 않은 필드는 거절하고, 내보낼 때 camelCase 이름을 쓴다."""

    model_config = ConfigDict(extra="forbid", serialize_by_alias=True)


# ---------------------------------------------------------------- 전사

class TranscribeRequest(_Model):
    """녹음 전사 요청. url은 Spring이 만든 짧은 TTL의 presigned GET 주소다."""

    url: str = Field(pattern=r"^https?://\S+$")


class Speaker(_Model):
    """화자 구분 결과. key는 STT 엔진이 붙인 라벨이고 팀원과의 연결은 Spring이 한다."""

    key: str


class Utterance(_Model):
    """발언 하나. 시각은 녹음 시작부터의 밀리초다."""

    speaker_key: str = Field(alias="speakerKey")
    start_ms: int = Field(alias="startMs", ge=0)
    end_ms: int = Field(alias="endMs", ge=0)
    text: _NonBlank

    @model_validator(mode="after")
    def _check_range(self) -> "Utterance":
        """끝나는 시각이 시작보다 앞서는 발언을 거절한다."""
        if self.end_ms < self.start_ms:
            raise ValueError("endMs는 startMs보다 작을 수 없습니다")
        return self


class TranscribeResponse(_Model):
    """전사 결과."""

    engine_version: str = Field(alias="engineVersion")
    speakers: list[Speaker]
    utterances: list[Utterance]


# ---------------------------------------------------------------- 추출 (LLM 출력)

class DecisionStatus(StrEnum):
    """DECIDED는 참석자가 동의한 결정, DEFERRED는 보류다."""

    DECIDED = "DECIDED"
    DEFERRED = "DEFERRED"


class LlmDecision(_Model):
    """회의에서 나온 결정 또는 보류 한 건."""

    text: str
    status: DecisionStatus
    source_utterance_indexes: list[int] = Field(alias="sourceUtteranceIndexes")


# dueAt 계약: 항상 YYYY-MM-DD(날짜만) 또는 null이다. Spring이 방 시간대 기준 그날의 끝으로
# 바꿔 Instant로 만든다. 형식 검증과 정규화는 nodes/meeting_extract.py가 한다
class LlmTaskCandidate(_Model):
    """회의에서 나온 할 일 후보 한 건."""

    title: str
    description: str
    volunteer_speaker_key: str | None = Field(alias="volunteerSpeakerKey")
    due_at: str | None = Field(alias="dueAt")
    required_skills: list[str] = Field(alias="requiredSkills")
    estimated_minutes: int | None = Field(alias="estimatedMinutes")
    step_texts: list[str] = Field(alias="stepTexts")
    source_utterance_indexes: list[int] = Field(alias="sourceUtteranceIndexes")


class LlmExtraction(_Model):
    """전사문에서 뽑은 회의 요약, 결정·보류 목록, 할 일 후보 목록."""

    summary: str
    decisions: list[LlmDecision]
    task_candidates: list[LlmTaskCandidate] = Field(alias="taskCandidates")


# ---------------------------------------------------------------- 추출 (요청·응답)

class ExtractRequest(_Model):
    """회의록 추출 요청. 발언의 순서(0부터)가 근거 인덱스의 기준이다."""

    utterances: list[Utterance] = Field(min_length=1, max_length=MAX_UTTERANCES)
    member_nicknames: list[str] = Field(alias="memberNicknames")


class Decision(LlmDecision):
    """검사를 마친 결정. 근거 인덱스는 실제 발언만 남고 오름차순이다."""


class TaskCandidate(LlmTaskCandidate):
    """검사를 마친 할 일 후보. candidateKey는 코드가 순서대로 붙인다(c1, c2, ...)."""

    candidate_key: str = Field(alias="candidateKey")


class ExtractResponse(_Model):
    """회의록 초안. 저장과 확정은 Spring이 사용자 확인 뒤에 한다."""

    summary: str
    decisions: list[Decision]
    task_candidates: list[TaskCandidate] = Field(alias="taskCandidates")
