"""회의 전사문에서 요약·결정·할 일 후보를 뽑는 실행 (이슈 #81).

    ExtractRequest(schemas/meeting.py) → run_meeting_extraction
        → LLMClient.generate → LlmExtraction → 코드 검사(_sanitize) → ExtractResponse

LLM은 문장(요약, 결정 문구, 할 일 제목)과 "어느 발언이 근거인가"만 정한다. 그 답을 그대로
믿지 않고 아래 규칙을 코드로 다시 지킨다. 프롬프트가 어겨져도 규칙이 깨지지 않게 하기 위해서다.

  1. 근거 인덱스: 존재하지 않는 발언 번호는 지운다. 근거가 하나도 안 남은 결정·할 일 후보는
     발언으로 뒷받침되지 않으므로 응답에서 뺀다.
  2. 동의 표현이 없으면 DEFERRED: DECIDED라고 답해도 근거 발언에 동의 표현이 없으면 보류로
     내린다. 애매하면 보류가 안전하다(결정을 잘못 확정하는 쪽이 더 해롭다).
  3. 추정 금지: 마감·예상 시간은 근거 발언에 숫자가 있을 때만, 담당 자원자는 근거 발언을
     한 화자일 때만 남기고 아니면 null로 바꾼다.
  4. candidateKey는 LLM이 아니라 코드가 순서대로(c1, c2, ...) 붙인다.

전사 원문, 요약, 결정 문구는 로그나 예외 메시지에 넣지 않는다(ai.md 6절).
부르는 곳은 app/main.py의 추출 API(Spring이 호출)다. 저장은 Spring이 사용자 확인 뒤에 한다.
"""

import json
from datetime import date, datetime

from app.llm.client import LLMClient
from app.prompts import Prompt
from app.schemas.meeting import (
    Decision,
    DecisionStatus,
    ExtractRequest,
    ExtractResponse,
    LlmExtraction,
    TaskCandidate,
)

# 쓰는 프롬프트 파일 번호 (prompts/minutes_extract.v1.md). 지시문을 고치면 새 파일을 만들고 올린다
MINUTES_EXTRACT_PROMPT_VERSION = 1
# 실행 기록에 남기는 출력 스키마 버전. LlmExtraction/ExtractResponse 모양을 바꾸면 올린다
MINUTES_EXTRACT_SCHEMA_VERSION = "minutes_extraction.v1"

# 동의 표현 목록. 근거 발언 중 하나라도 이 표현을 포함해야 DECIDED로 인정한다.
# 한국어 구어체의 대표 표현만 모은 보수적인 목록이다. "정하자", "결정", "하죠"처럼 보류
# 발언("나중에 정하자")에도 들어가는 말은 일부러 뺐다. 여기에 없는 표현은 보류가 되므로
# "결정을 놓치는" 쪽으로만 틀린다. 표현이 부족하면 이 목록을 늘린다
_AGREEMENT_MARKERS = (
    "좋아", "좋습니다", "좋네", "좋겠", "동의", "찬성", "그렇게 해", "그렇게 하",
    "그렇게 합", "그렇게 가", "그렇게 진행", "그렇게 하자", "그래요", "그래 ", "그러죠",
    "그럽시다", "오케이", "ok", "알겠", "네 그렇게", "맞아요", "맞습니다",
)


def _has_agreement(texts: list[str]) -> bool:
    """발언들 중에 동의 표현이 있는지 본다. 대소문자는 구분하지 않는다."""
    joined = " ".join(texts).lower()
    return any(marker in joined for marker in _AGREEMENT_MARKERS)


def _valid_indexes(indexes: list[int], count: int) -> list[int]:
    """실제 발언 번호(0 ~ count-1)만 중복 없이 오름차순으로 남긴다."""
    return sorted({index for index in indexes if 0 <= index < count})


def _has_digit(texts: list[str]) -> bool:
    """발언에 숫자(날짜·시간 표현)가 있는지 본다."""
    return any(char.isdigit() for text in texts for char in text)


def _valid_due(due_at: str | None) -> str | None:
    """YYYY-MM-DD 또는 ISO 8601 일시로 읽히는 값만 남긴다. 읽지 못하면 null이다."""
    if due_at is None:
        return None
    try:
        # date.fromisoformat은 날짜만, datetime.fromisoformat은 시각까지 읽는다
        try:
            date.fromisoformat(due_at)
        except ValueError:
            datetime.fromisoformat(due_at)
    except ValueError:
        return None
    return due_at


def _sanitize(extraction: LlmExtraction, request: ExtractRequest) -> ExtractResponse:
    """LLM의 답에 위 규칙 1~4를 적용해 응답으로 바꾼다."""
    utterances = request.utterances
    count = len(utterances)

    decisions: list[Decision] = []
    for item in extraction.decisions:
        indexes = _valid_indexes(item.source_utterance_indexes, count)
        if not indexes:
            continue  # 규칙 1: 근거가 없으면 뺀다
        status = item.status
        if status == DecisionStatus.DECIDED and not _has_agreement(
            [utterances[i].text for i in indexes]
        ):
            status = DecisionStatus.DEFERRED  # 규칙 2
        decisions.append(
            Decision(
                text=item.text,
                status=status,
                sourceUtteranceIndexes=indexes,
            )
        )

    candidates: list[TaskCandidate] = []
    for item in extraction.task_candidates:
        indexes = _valid_indexes(item.source_utterance_indexes, count)
        if not indexes:
            continue
        cited = [utterances[i] for i in indexes]
        cited_texts = [u.text for u in cited]
        # 규칙 3: 담당 자원자는 근거 발언을 한 화자 중에서만 인정한다
        volunteer = item.volunteer_speaker_key
        if volunteer is not None and volunteer not in {u.speaker_key for u in cited}:
            volunteer = None
        # 마감·예상 시간은 근거 발언에 숫자가 없으면 모델이 지어낸 것으로 본다
        due_at = _valid_due(item.due_at) if _has_digit(cited_texts) else None
        minutes = item.estimated_minutes
        if minutes is not None and (minutes <= 0 or not _has_digit(cited_texts)):
            minutes = None
        candidates.append(
            TaskCandidate(
                candidateKey=f"c{len(candidates) + 1}",  # 규칙 4
                title=item.title,
                description=item.description,
                volunteerSpeakerKey=volunteer,
                dueAt=due_at,
                requiredSkills=item.required_skills,
                estimatedMinutes=minutes,
                stepTexts=item.step_texts,
                sourceUtteranceIndexes=indexes,
            )
        )

    return ExtractResponse(
        summary=extraction.summary,
        decisions=decisions,
        taskCandidates=candidates,
    )


async def run_meeting_extraction(
    llm: LLMClient, request: ExtractRequest, *, prompt: Prompt
) -> ExtractResponse:
    """전사문에서 회의록 초안을 만든다.

    Args:
        llm: LLM 공통 클라이언트 (temperature 0, 형식 오류 시 1회 재시도)
        request: 검증을 마친 추출 요청
        prompt: load_prompt("minutes_extract", MINUTES_EXTRACT_PROMPT_VERSION)의 결과

    Returns:
        근거·동의·추정 검사를 마친 응답

    Raises:
        ExtractionFailedError: 2번 모두 형식에 맞는 답을 못 받음
        Exception: 모델 호출의 통신 오류는 SDK 예외 그대로 올라간다. 메시지에 입력이 들어
            있을 수 있으므로 부르는 쪽은 그대로 로그에 남기지 않는다
    """
    # 발언 속 문장이 지시로 읽히지 않도록 JSON 데이터로만 보낸다. 시각(startMs 등)은 추출에
    # 필요 없어 보내지 않는다. index는 요청 목록의 순서이고 근거 인덱스의 기준이다
    payload = {
        "utterances": [
            {"index": i, "speakerKey": u.speaker_key, "text": u.text}
            for i, u in enumerate(request.utterances)
        ],
        "memberNicknames": request.member_nicknames,
    }
    extraction = await llm.generate(
        instructions=prompt.text,
        input=json.dumps(payload, ensure_ascii=False),
        output_type=LlmExtraction,
    )
    return _sanitize(extraction, request)
