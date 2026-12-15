"""회의 전사문에서 요약·결정·할 일 후보를 뽑는 실행 (이슈 #81).

    ExtractRequest(schemas/meeting.py) → run_meeting_extraction
        → LLMClient.generate → LlmExtraction → 코드 검사(_sanitize) → ExtractResponse

LLM은 문장(요약, 결정 문구, 할 일 제목)과 "어느 발언이 근거인가"만 정한다. 그 답을 그대로
믿지 않고 아래 규칙을 코드로 다시 지킨다. 프롬프트가 어겨져도 규칙이 깨지지 않게 하기 위해서다.

  1. 근거 인덱스: 존재하지 않는 발언 번호는 지운다. 근거가 하나도 안 남은 결정·할 일 후보는
     발언으로 뒷받침되지 않으므로 응답에서 뺀다.
  2. 동의 표현이 없으면 DEFERRED: DECIDED라고 답해도 제안자와 다른 화자의 (부정이 없는) 동의
     발언이 근거에 없으면 보류로 내린다. 애매하면 보류가 안전하다(결정을 잘못 확정하는 쪽이 더 해롭다).
  3. 추정 금지: 마감은 근거 발언의 월·일과 일치할 때만(YYYY-MM-DD, Spring이 방 시간대 기준
     그날의 끝으로 바꿔 쓴다), 예상 시간은 분·시간 표현이 있을 때만, 담당 자원자는 자원 표현을
     쓴 화자일 때만 남기고 아니면 null로 바꾼다.
  4. candidateKey는 LLM이 아니라 코드가 순서대로(c1, c2, ...) 붙인다.

전사 원문, 요약, 결정 문구는 로그나 예외 메시지에 넣지 않는다(ai.md 6절).
부르는 곳은 app/main.py의 추출 API(Spring이 호출)다. 저장은 Spring이 사용자 확인 뒤에 한다.
"""

import json
import re
from datetime import date

from app.llm.client import LLMClient
from app.prompts import Prompt
from app.schemas.meeting import (
    Decision,
    DecisionStatus,
    ExtractRequest,
    ExtractResponse,
    LlmExtraction,
    TaskCandidate,
    Utterance,
)

_ISO_DATE = re.compile(r"\d{4}-\d{2}-\d{2}")

# 쓰는 프롬프트 파일 번호 (prompts/minutes_extract.v1.md). 지시문을 고치면 새 파일을 만들고 올린다
MINUTES_EXTRACT_PROMPT_VERSION = 1
# 실행 기록에 남기는 출력 스키마 버전. LlmExtraction/ExtractResponse 모양을 바꾸면 올린다
MINUTES_EXTRACT_SCHEMA_VERSION = "minutes_extraction.v1"

# 동의 표현 목록. 발언 하나에 이 표현이 있고 부정 표현이 없어야 "동의 발언"이다.
# 한국어 구어체의 대표 표현만 모은 보수적인 목록이다. "정하자", "결정", "하죠"처럼 보류
# 발언("나중에 정하자")에도 들어가는 말은 일부러 뺐다. 여기에 없는 표현은 보류가 되므로
# "결정을 놓치는" 쪽으로만 틀린다. 표현이 부족하면 이 목록을 늘린다
_AGREEMENT_MARKERS = (
    "좋아", "좋습니다", "좋네", "좋겠", "동의", "찬성", "그렇게 해", "그렇게 하",
    "그렇게 합", "그렇게 가", "그렇게 진행", "그래요", "그래 ", "그러죠",
    "그럽시다", "오케이", "알겠", "네 그렇게", "맞아요", "맞습니다",
)
# 영어 ok는 부분 문자열로 찾으면 book·look에 걸린다. 앞뒤가 영문자가 아닐 때만 인정한다
_OK_WORD = re.compile(r"(?<![a-z])ok(?![a-z])")
# 부정 표현. 같은 발언에 있으면 동의로 치지 않는다("동의하지 않아요", "찬성 못 하겠어요")
# "안" 한 글자는 "안건"에 걸려 넣지 않고 "안 좋"처럼 구문으로만 둔다
_NEGATION_MARKERS = ("못", "않", "아니", "반대", "싫", "안 좋", "별로", "글쎄")
# 자원 표현. 근거 발언에 있어야 그 화자를 담당 자원자로 인정한다
# "알겠습니다", "좋겠어요"는 자원이 아니므로 "겠습니다"·"겠어요"는 넣지 않는다
_VOLUNTEER_MARKERS = ("제가", "할게", "하겠", "맡겠", "맡을게", "할래")
# 예상 시간 단위 표현. "분담", "분야"의 분은 제외한다
_DURATION = re.compile(r"(\d+|[한두세네]|반)\s*(시간|분)(?!담|야)")


def _is_agreement(text: str) -> bool:
    """발언 하나가 동의 발언인지 본다. 부정 표현이 함께 있으면 아니다."""
    lowered = text.lower()
    if any(marker in lowered for marker in _NEGATION_MARKERS):
        return False
    return _OK_WORD.search(lowered) is not None or any(
        marker in lowered for marker in _AGREEMENT_MARKERS
    )


def _has_agreement(cited: list[Utterance]) -> bool:
    """근거 발언 중 제안자와 다른 화자의 동의 발언이 있는지 본다.

    제안자는 근거 중 가장 앞선 발언의 화자로 본다. 제안자 본인의 동의 표현만으로는
    팀의 결정이 아니다.
    """
    proposer = cited[0].speaker_key
    return any(u.speaker_key != proposer and _is_agreement(u.text) for u in cited[1:])


def _valid_indexes(indexes: list[int], count: int) -> list[int]:
    """실제 발언 번호(0 ~ count-1)만 중복 없이 오름차순으로 남긴다."""
    return sorted({index for index in indexes if 0 <= index < count})


def _is_volunteer(speaker_key: str, cited: list[Utterance]) -> bool:
    """근거 발언 중 그 화자가 자원 표현으로 말한 발언이 있는지 본다(부정 표현이 있으면 제외)."""
    return any(
        u.speaker_key == speaker_key
        and any(m in u.text for m in _VOLUNTEER_MARKERS)
        and not any(m in u.text for m in _NEGATION_MARKERS)
        for u in cited
    )


def _has_duration(texts: list[str]) -> bool:
    """발언에 "30분", "두 시간" 같은 시간 단위 표현이 있는지 본다."""
    return any(_DURATION.search(text) for text in texts)


def _valid_due(due_at: str | None, texts: list[str]) -> str | None:
    """마감을 검증해 YYYY-MM-DD로 돌려준다. 검증에 실패하면 null이다.

    계약: 이 값은 날짜뿐이다. Spring이 방 시간대 기준 그날의 끝으로 바꿔 Instant로 만든다.
    통과 조건은 두 가지다.
      1. 정확히 YYYY-MM-DD이고 실제 있는 날짜다(20261220, 2026-W51-1, 일시 문자열은 거부).
      2. 근거 발언에 같은 월·일이 있다("12월 20일", "12/20", 같은 날짜 문자열).
    """
    if due_at is None or not _ISO_DATE.fullmatch(due_at):
        return None
    try:
        parsed = date.fromisoformat(due_at)
    except ValueError:
        return None
    month, day = parsed.month, parsed.day
    patterns = (
        rf"(?<!\d)0?{month}\s*월\s*0?{day}\s*일",
        rf"(?<!\d)0?{month}\s*[/.\-]\s*0?{day}(?!\d)",
    )
    joined = " ".join(texts)
    if due_at in joined or any(re.search(p, joined) for p in patterns):
        return due_at
    return None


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
            [utterances[i] for i in indexes]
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
        # 규칙 3: 담당 자원자는 근거 발언에서 자원 표현을 쓴 화자만 인정한다(제안만 한 화자는 null)
        volunteer = item.volunteer_speaker_key
        if volunteer is not None and not _is_volunteer(volunteer, cited):
            volunteer = None
        # 마감은 근거 발언의 월·일과 일치할 때만, 예상 시간은 시간 단위 표현이 있을 때만 남긴다
        due_at = _valid_due(item.due_at, cited_texts)
        minutes = item.estimated_minutes
        if minutes is not None and (minutes <= 0 or not _has_duration(cited_texts)):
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
