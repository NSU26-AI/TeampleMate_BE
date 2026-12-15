import json

from pydantic import model_validator

from app.llm.client import LLMClient
from app.prompts import Prompt
from app.schemas.devil_cards import (
    AssessmentBatch,
    Decision,
    DevilCard,
    DevilCardsRequest,
    DevilCardsResponse,
    Utterance,
)

WINDOW_MS = 60_000
MAX_WINDOW_REFERENCES = 500
type IndexedUtterance = tuple[int, Utterance]
type DecisionWindow = tuple[Decision, list[IndexedUtterance]]


class TooManyWindowReferences(ValueError):
    pass


def decision_windows(request: DevilCardsRequest) -> list[DecisionWindow]:
    windows = []
    count = 0
    decided = (d for d in request.decisions if d.status == "DECIDED")
    for decision in sorted(
        decided, key=lambda d: (d.source_utterance_indexes[0], d.id)
    ):
        index = decision.source_utterance_indexes[0]
        proposal = request.utterances[index]
        following = [
            (i, u)
            for i, u in enumerate(request.utterances[index + 1 :], start=index + 1)
            if u.start_ms <= proposal.end_ms + WINDOW_MS
        ]
        if any(u.speaker_key != proposal.speaker_key for _, u in following):
            count += len(following)
            if count > MAX_WINDOW_REFERENCES:
                raise TooManyWindowReferences()
            windows.append((decision, following))
    return windows


def grounded_assessment_type(
    windows: list[DecisionWindow], request: DevilCardsRequest
) -> type[AssessmentBatch]:
    expected = {d.id: [i for i, _ in utterances] for d, utterances in windows}
    proposers = {
        d.id: request.utterances[d.source_utterance_indexes[0]].speaker_key
        for d, _ in windows
    }

    class GroundedAssessment(AssessmentBatch):
        @model_validator(mode="after")
        def check_evidence(self):
            ids = [d.decision_id for d in self.decisions]
            if len(ids) != len(set(ids)) or set(ids) != set(expected):
                raise ValueError("결정 목록이 입력과 다릅니다")
            for decision in self.decisions:
                if [u.index for u in decision.utterances] != expected[
                    decision.decision_id
                ]:
                    raise ValueError("발언 근거가 입력과 다릅니다")
                if any(
                    u.stance == "AGREE_ONLY"
                    and request.utterances[u.index].speaker_key
                    == proposers[decision.decision_id]
                    for u in decision.utterances
                ):
                    raise ValueError("제안자 자신의 발언은 동의 근거가 될 수 없습니다")
                agreement_only = all(
                    u.stance == "AGREE_ONLY" for u in decision.utterances
                )
                if agreement_only:
                    q = decision.question
                    if (
                        q is None
                        or q[-1] not in "?？"
                        or q.count("?") + q.count("？") != 1
                    ):
                        raise ValueError("점검 질문 하나가 필요합니다")
                elif decision.question is not None:
                    raise ValueError("동의만 있는 결정에만 질문을 작성할 수 있습니다")
            return self

    return GroundedAssessment


async def generate_devil_cards(
    llm: LLMClient, request: DevilCardsRequest, *, prompt: Prompt, model_id: str
) -> DevilCardsResponse:
    windows = decision_windows(request)
    if not windows:
        return DevilCardsResponse(
            cards=[], modelId=model_id, promptVersion=prompt.prompt_version
        )
    facts = []
    for decision, utterances in windows:
        proposal = request.utterances[decision.source_utterance_indexes[0]]
        facts.append(
            {
                "decisionId": decision.id,
                "decision": decision.text,
                "proposal": {"speakerKey": proposal.speaker_key, "text": proposal.text},
                "following": [
                    {"index": i, "speakerKey": u.speaker_key, "text": u.text}
                    for i, u in utterances
                ],
            }
        )
    result = await llm.generate(
        instructions=prompt.text,
        input=json.dumps(facts, ensure_ascii=False),
        output_type=grounded_assessment_type(windows, request),
    )
    by_id = {d.decision_id: d for d in result.decisions}
    cards = []
    for decision, _ in windows:
        assessment = by_id[decision.id]
        if assessment.question is not None and all(
            u.stance == "AGREE_ONLY" for u in assessment.utterances
        ):
            cards.append(
                DevilCard(
                    decisionId=decision.id,
                    question=assessment.question,
                    sourceUtteranceIndexes=[u.index for u in assessment.utterances],
                )
            )
            if len(cards) == 2:
                break
    return DevilCardsResponse(
        cards=cards, modelId=model_id, promptVersion=prompt.prompt_version
    )
