"""회의 화자 후보·과거 결정 충돌 검토 API (#102)."""

import json

import pytest
from fastapi.testclient import TestClient
from pydantic import ValidationError

from app.llm.client import LLMClient
from app.main import app
from app.nodes.meeting_review import infer_speaker_candidates, review_decision_conflicts
from app.prompts import Prompt
from app.schemas.meeting_review import ConflictReviewRequest, SpeakerGuessRequest
from tests.fakes import FakeGemini, text_response

PROMPT = Prompt(text="test", prompt_version="test.v1")
AUTH = {"Authorization": "Bearer test-service-token"}


def _llm(answer):
    fake = FakeGemini(text_response(json.dumps(answer, ensure_ascii=False)))
    return LLMClient(client=fake, model="fake"), fake


@pytest.mark.asyncio
async def test_speaker_guess_requires_same_speaker_self_intro_and_candidate_nickname():
    request = SpeakerGuessRequest.model_validate({
        "memberCandidates": [{"memberId": "12", "nickname": "소현"}],
        "utterances": [
            {"speakerKey": "S1", "text": "안녕하세요, 저는 소현입니다."},
            {"speakerKey": "S2", "text": "소현님이 발표를 맡았어요."},
        ],
    })
    llm, fake = _llm({"guesses": [
        {"speakerKey": "S1", "memberId": "12", "sourceUtteranceIndex": 0},
        {"speakerKey": "S2", "memberId": "12", "sourceUtteranceIndex": 1},
    ]})

    result = await infer_speaker_candidates(llm, request, prompt=PROMPT)

    assert [item.model_dump(by_alias=True) for item in result.guesses] == [
        {"speakerKey": "S1", "memberId": "12", "sourceUtteranceIndex": 0},
        {"speakerKey": "S2", "memberId": None, "sourceUtteranceIndex": None},
    ]
    assert "소현님이 발표를 맡았어요" in fake.calls[0]["contents"]


@pytest.mark.asyncio
async def test_missing_self_intro_returns_unmapped_candidates():
    request = SpeakerGuessRequest.model_validate({
        "memberCandidates": [{"memberId": "12", "nickname": "소현"}],
        "utterances": [{"speakerKey": "S1", "text": "오늘은 제가 발표할게요."}],
    })
    llm, fake = _llm({"guesses": []})

    result = await infer_speaker_candidates(llm, request, prompt=PROMPT)

    assert result.guesses[0].member_id is None
    assert len(fake.calls) == 1


def _conflict_request():
    return ConflictReviewRequest.model_validate({
        "roomId": "1", "currentMeetingId": "10",
        "decisions": [{"id": "501", "text": "이번에는 PostgreSQL을 사용한다."}],
        "memoryHits": [
            {"roomId": "1", "meetingId": "9", "sourceId": "401", "sourceType": "DECISION",
             "text": "저장소는 MySQL로 결정한다.", "version": 2},
            {"roomId": "1", "meetingId": "10", "sourceId": "402", "sourceType": "DECISION",
             "text": "현재 회의 결정", "version": 1},
            {"roomId": "2", "meetingId": "8", "sourceId": "403", "sourceType": "DECISION",
             "text": "다른 방 자료", "version": 1},
            {"roomId": "1", "meetingId": "8", "sourceId": "404", "sourceType": "UTTERANCE",
             "text": "과거 발언", "version": 1},
        ],
    })


@pytest.mark.asyncio
async def test_conflict_review_passes_only_other_meetings_decisions_from_same_room():
    request = _conflict_request()
    llm, fake = _llm({"conflicts": [{
        "currentDecisionId": "501", "previousDecisionId": "401",
        "quote": "저장소는 MySQL로 결정한다", "reason": "저장소 선택이 다릅니다.",
    }]})

    result = await review_decision_conflicts(llm, request, prompt=PROMPT)

    prompt_input = fake.calls[0]["contents"]
    assert "다른 방 자료" not in prompt_input
    assert "현재 회의 결정" not in prompt_input
    assert "과거 발언" not in prompt_input
    assert result.conflicts[0].previous_decision_id == "401"


@pytest.mark.asyncio
async def test_conflict_review_accepts_existing_spring_memory_hit_contract():
    """A096은 roomId를 내보내지 않고, roomId로 범위 제한한 검색 결과를 반환한다."""
    payload = _conflict_request().model_dump(by_alias=True)
    payload["memoryHits"] = [{
        key: value for key, value in payload["memoryHits"][0].items() if key != "roomId"
    }]
    request = ConflictReviewRequest.model_validate(payload)
    llm, fake = _llm({"conflicts": []})

    await review_decision_conflicts(llm, request, prompt=PROMPT)

    assert len(fake.calls) == 1


@pytest.mark.asyncio
async def test_conflict_review_discards_forged_ids_and_non_exact_quotes():
    llm, _ = _llm({"conflicts": [
        {"currentDecisionId": "999", "previousDecisionId": "401", "quote": "저장소는 MySQL로 결정한다", "reason": "x"},
        {"currentDecisionId": "501", "previousDecisionId": "403", "quote": "다른 방 자료", "reason": "x"},
        {"currentDecisionId": "501", "previousDecisionId": "401", "quote": "유사한 문구를 지어냄", "reason": "x"},
    ]})

    result = await review_decision_conflicts(llm, _conflict_request(), prompt=PROMPT)

    assert result.conflicts == []


@pytest.mark.asyncio
async def test_conflict_review_skips_model_when_no_eligible_memories():
    request = _conflict_request().model_dump(by_alias=True)
    request["memoryHits"] = request["memoryHits"][1:]
    parsed = ConflictReviewRequest.model_validate(request)
    llm, fake = _llm({"conflicts": []})

    result = await review_decision_conflicts(llm, parsed, prompt=PROMPT)

    assert result.conflicts == []
    assert fake.calls == []


def test_duplicate_current_decision_ids_are_rejected():
    payload = _conflict_request().model_dump(by_alias=True)
    payload["decisions"].append(payload["decisions"][0])
    with pytest.raises(ValidationError):
        ConflictReviewRequest.model_validate(payload)


def test_api_requires_service_token():
    response = TestClient(app).post("/internal/v1/meetings/speaker-guesses", json={
        "memberCandidates": [{"memberId": "12", "nickname": "소현"}],
        "utterances": [{"speakerKey": "S1", "text": "저는 소현입니다."}],
    })
    assert response.status_code == 401
