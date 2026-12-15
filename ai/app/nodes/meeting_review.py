"""회의 화자 후보와 과거 결정 충돌을 근거에 묶어 검토한다 (#102)."""

import json
import re

from app.llm.client import LLMClient
from app.prompts import Prompt
from app.schemas.meeting_review import (
    ConflictReviewRequest,
    ConflictReviewResponse,
    DecisionConflict,
    LlmConflictBatch,
    LlmSpeakerGuessBatch,
    MemberCandidate,
    SpeakerGuess,
    SpeakerGuessRequest,
    SpeakerGuessResponse,
)


def _is_self_introduction(text: str, nickname: str) -> bool:
    """닉네임이 자기소개 문장에 실제로 등장하는지 보수적으로 확인한다."""
    escaped = re.escape(nickname)
    patterns = (
        rf"(?:저는|제가|저희는|내 이름은|제 이름은)\s*(?:제 이름은\s*)?{escaped}(?:\s|[,，.!?。]|$)",
        rf"{escaped}(?:이라고|라고)\s*(?:합니다|해요|불러요|불러주세요)",
        rf"{escaped}\s*(?:입니다|이에요|예요)",
    )
    return any(re.search(pattern, text) for pattern in patterns)


async def infer_speaker_candidates(
    llm: LLMClient,
    request: SpeakerGuessRequest,
    *,
    prompt: Prompt,
) -> SpeakerGuessResponse:
    """자기소개 발언으로 뒷받침되는 팀원 매핑 후보만 반환한다."""
    speaker_keys = list(dict.fromkeys(item.speaker_key for item in request.utterances))
    payload = {
        "memberCandidates": [item.model_dump(by_alias=True) for item in request.member_candidates],
        "utterances": [
            {"index": index, **item.model_dump(by_alias=True)}
            for index, item in enumerate(request.utterances)
        ],
    }
    guesses = await llm.generate(
        instructions=prompt.text,
        input=json.dumps(payload, ensure_ascii=False),
        output_type=LlmSpeakerGuessBatch,
    )

    members = {item.member_id: item for item in request.member_candidates}
    utterances = request.utterances
    by_speaker = {key: None for key in speaker_keys}
    used_members: set[str] = set()
    seen_speakers: set[str] = set()
    for guess in guesses.guesses:
        if guess.speaker_key not in by_speaker or guess.speaker_key in seen_speakers:
            continue
        seen_speakers.add(guess.speaker_key)
        if guess.source_utterance_index >= len(utterances):
            continue
        utterance = utterances[guess.source_utterance_index]
        member = members.get(guess.member_id)
        if (
            member is None
            or guess.member_id in used_members
            or utterance.speaker_key != guess.speaker_key
            or member.nickname not in utterance.text
            or not _is_self_introduction(utterance.text, member.nickname)
        ):
            continue
        by_speaker[guess.speaker_key] = (guess.member_id, guess.source_utterance_index)
        used_members.add(guess.member_id)

    return SpeakerGuessResponse(
        guesses=[
            SpeakerGuess(
                speakerKey=key,
                memberId=by_speaker[key][0] if by_speaker[key] else None,
                sourceUtteranceIndex=by_speaker[key][1] if by_speaker[key] else None,
            )
            for key in speaker_keys
        ]
    )


async def review_decision_conflicts(
    llm: LLMClient,
    request: ConflictReviewRequest,
    *,
    prompt: Prompt,
) -> ConflictReviewResponse:
    """동일 방의 다른 회의에서 나온 과거 결정과 비교하고 인용을 검증한다."""
    eligible = [
        hit for hit in request.memory_hits
        if hit.room_id in (None, request.room_id)
        and hit.meeting_id != request.current_meeting_id
        and hit.source_type == "DECISION"
    ]
    if not eligible:
        return ConflictReviewResponse(conflicts=[])

    payload = {
        "currentDecisions": [item.model_dump(by_alias=True) for item in request.decisions],
        "previousDecisions": [item.model_dump(by_alias=True) for item in eligible],
    }
    result = await llm.generate(
        instructions=prompt.text,
        input=json.dumps(payload, ensure_ascii=False),
        output_type=LlmConflictBatch,
    )

    current_by_id = {item.id: item for item in request.decisions}
    previous_by_id = {item.source_id: item for item in eligible}
    accepted: list[DecisionConflict] = []
    seen: set[tuple[str, str]] = set()
    for conflict in result.conflicts:
        key = (conflict.current_decision_id, conflict.previous_decision_id)
        current = current_by_id.get(conflict.current_decision_id)
        previous = previous_by_id.get(conflict.previous_decision_id)
        if (
            current is None
            or previous is None
            or not conflict.quote
            or conflict.quote not in previous.text
            or key in seen
        ):
            continue
        seen.add(key)
        accepted.append(
            DecisionConflict(
                currentDecisionId=current.id,
                previousDecisionId=previous.source_id,
                quote=conflict.quote,
                reason=conflict.reason,
            )
        )
    return ConflictReviewResponse(conflicts=accepted)
