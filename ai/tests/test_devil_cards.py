import asyncio
import json

import pytest
from fastapi.testclient import TestClient
from pydantic import ValidationError

from app.config import Settings
from app.deps import get_llm_client, get_settings
from app.llm.client import ExtractionFailedError, LLMClient
from app.main import app
from app.nodes.devil_cards import decision_windows, generate_devil_cards
from app.prompts import Prompt
from app.schemas.devil_cards import DevilCardsRequest
from tests.fakes import FakeGemini, text_response

PROMPT = Prompt(text="test", prompt_version="devil_cards.v1")
AUTH = {"Authorization": "Bearer test-service-token"}


def request():
    return DevilCardsRequest.model_validate(
        {
            "decisions": [
                {
                    "id": "1",
                    "text": "DB 결정",
                    "status": "DECIDED",
                    "sourceUtteranceIndexes": [0, 1],
                }
            ],
            "utterances": [
                {
                    "speakerKey": "S1",
                    "startMs": 0,
                    "endMs": 1000,
                    "text": "DB는 MySQL로 할까요?",
                },
                {
                    "speakerKey": "S2",
                    "startMs": 2000,
                    "endMs": 3000,
                    "text": "네 좋아요",
                },
                {
                    "speakerKey": "S3",
                    "startMs": 61000,
                    "endMs": 62000,
                    "text": "동의해요",
                },
                {
                    "speakerKey": "S2",
                    "startMs": 61001,
                    "endMs": 63000,
                    "text": "근거가 있어요",
                },
            ],
        }
    )


def assessment(decision="1", stances=None, question="서버에서 MySQL을 쓸 수 있나요?"):
    if stances is None:
        stances = [(1, "AGREE_ONLY"), (2, "AGREE_ONLY")]
    return {
        "decisionId": decision,
        "utterances": [{"index": index, "stance": stance} for index, stance in stances],
        "question": question,
    }


def llm_for(*answers):
    fake = FakeGemini(
        *(text_response(json.dumps(a, ensure_ascii=False)) for a in answers)
    )
    return LLMClient(client=fake, model="fake"), fake


def test_window_includes_exactly_sixty_seconds():
    windows = decision_windows(request())
    assert [i for i, _ in windows[0][1]] == [1, 2]


async def test_cards_use_only_grounded_evidence():
    llm, fake = llm_for({"decisions": [assessment()]})
    response = await generate_devil_cards(
        llm, request(), prompt=PROMPT, model_id="fake"
    )
    assert response.cards[0].decision_id == "1"
    assert response.cards[0].source_utterance_indexes == [1, 2]
    assert "근거가 있어요" not in fake.calls[0]["contents"]


@pytest.mark.parametrize("stance", ["OPPOSITION", "REASON", "OTHER"])
async def test_reason_opposition_or_ambiguity_suppresses_card(stance):
    llm, _ = llm_for(
        {
            "decisions": [
                assessment(stances=[(1, "AGREE_ONLY"), (2, stance)], question=None)
            ]
        }
    )
    result = await generate_devil_cards(llm, request(), prompt=PROMPT, model_id="fake")
    assert result.cards == []


@pytest.mark.parametrize(
    "bad",
    [
        assessment(stances=[(1, "AGREE_ONLY")]),
        assessment(stances=[(1, "AGREE_ONLY"), (99, "AGREE_ONLY")]),
        assessment(decision="99"),
        assessment(question="첫 질문? 둘째 질문?"),
        assessment(stances=[(1, "AGREE_ONLY"), (2, "REASON")]),
    ],
)
async def test_invalid_evidence_or_question_is_rejected(bad):
    body = {"decisions": [bad]}
    llm, fake = llm_for(body, body)
    with pytest.raises(ExtractionFailedError):
        await generate_devil_cards(llm, request(), prompt=PROMPT, model_id="fake")
    assert len(fake.calls) == 2


async def test_at_most_two_cards_in_proposal_order():
    data = request().model_dump(by_alias=True)
    data["decisions"] = [
        {
            "id": str(i),
            "text": f"결정 {i}",
            "status": "DECIDED",
            "sourceUtteranceIndexes": [0, 1],
        }
        for i in (3, 2, 1)
    ]
    body = {"decisions": [assessment(str(i)) for i in (3, 2, 1)]}
    llm, _ = llm_for(body)
    result = await generate_devil_cards(
        llm, DevilCardsRequest.model_validate(data), prompt=PROMPT, model_id="fake"
    )
    assert [c.decision_id for c in result.cards] == ["1", "2"]


async def test_no_other_speaker_or_deferred_avoids_model_call():
    data = request().model_dump(by_alias=True)
    for utterance in data["utterances"]:
        utterance["speakerKey"] = "S1"
    llm, fake = llm_for()
    result = await generate_devil_cards(
        llm, DevilCardsRequest.model_validate(data), prompt=PROMPT, model_id="fake"
    )
    assert result.cards == [] and not fake.calls
    data = request().model_dump(by_alias=True)
    data["decisions"][0]["status"] = "DEFERRED"
    assert decision_windows(DevilCardsRequest.model_validate(data)) == []


def test_invalid_transcript_references():
    data = request().model_dump(by_alias=True)
    data["decisions"][0]["sourceUtteranceIndexes"] = [99]
    with pytest.raises(ValidationError):
        DevilCardsRequest.model_validate(data)
    data = request().model_dump(by_alias=True)
    data["utterances"][1]["startMs"] = -1
    with pytest.raises(ValidationError):
        DevilCardsRequest.model_validate(data)


def test_authenticated_api_and_provider_failure():
    settings = Settings(spring_service_token="test-service-token")
    app.dependency_overrides[get_settings] = lambda: settings
    llm = LLMClient(
        client=FakeGemini(RuntimeError("private provider detail")), model="fake"
    )
    app.dependency_overrides[get_llm_client] = lambda: llm
    try:
        client = TestClient(app)
        body = request().model_dump(by_alias=True)
        assert client.post("/internal/v1/devil-cards", json=body).status_code == 401
        response = client.post("/internal/v1/devil-cards", json=body, headers=AUTH)
        assert response.status_code == 503
        assert "private" not in response.text
    finally:
        app.dependency_overrides.clear()


async def test_cancelled_model_is_not_swallowed():
    class Cancelled:
        async def generate(self, **kwargs):
            raise asyncio.CancelledError()

    with pytest.raises(asyncio.CancelledError):
        await generate_devil_cards(
            Cancelled(), request(), prompt=PROMPT, model_id="fake"
        )


async def test_proposer_agreement_cannot_be_used_as_evidence():
    data = request().model_dump(by_alias=True)
    data["utterances"][1]["speakerKey"] = "S1"
    body = {"decisions": [assessment()]}
    llm, _ = llm_for(body, body)
    with pytest.raises(ExtractionFailedError):
        await generate_devil_cards(
            llm, DevilCardsRequest.model_validate(data), prompt=PROMPT, model_id="fake"
        )


def test_authenticated_card_response():
    settings = Settings(spring_service_token="test-service-token")
    llm, _ = llm_for({"decisions": [assessment()]})
    app.dependency_overrides[get_settings] = lambda: settings
    app.dependency_overrides[get_llm_client] = lambda: llm
    try:
        response = TestClient(app).post(
            "/internal/v1/devil-cards",
            headers=AUTH,
            json=request().model_dump(by_alias=True),
        )
        assert response.status_code == 200
        assert response.json()["cards"][0]["sourceUtteranceIndexes"] == [1, 2]
    finally:
        app.dependency_overrides.clear()
