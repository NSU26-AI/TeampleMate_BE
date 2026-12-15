import asyncio
import base64
import json
from datetime import date
from io import BytesIO

import pytest
from fastapi.testclient import TestClient
from PIL import Image
from pydantic import ValidationError

from app.config import Settings
from app.deps import get_llm_client, get_settings
from app.llm.client import ExtractionFailedError, LLMClient
from app.main import app
from app.nodes.meeting_advisor import advise_meeting
from app.nodes.plan_suggester import (
    PlanConstraintError,
    confirm_plan,
    plan_windows,
    suggest_plan,
)
from app.nodes.readiness_summary import readiness_items, summarize_readiness
from app.prompts import Prompt
from app.schemas.planning import (
    AssignmentConfirm,
    AssignmentExtractRequest,
    MeetingAdviceRequest,
    PlanConfirmation,
    PlanRequest,
    ReadinessRequest,
)
from tests.fakes import FakeGemini, text_response

AUTH = {"Authorization": "Bearer test-service-token"}
PROMPT = Prompt(text="test", prompt_version="test.v1")


def assignment():
    return {
        "id": "1",
        "state": "CONFIRMED",
        "version": 2,
        "title": "보고서",
        "goal": "조사 보고서 작성",
        "deadlineAt": "2026-12-30T18:00:00+09:00",
        "intermediateDeadlines": [
            {"title": "자료 조사", "dueAt": "2026-12-20T12:00:00+09:00"}
        ],
        "deliverables": [{"id": "2", "title": "보고서"}],
        "rubricItems": [{"id": "3", "title": "근거", "points": 20}],
    }


def plan_request(**changes):
    mode = "AVAILABILITY" if "dailyAvailability" in changes else "CALENDAR"
    return PlanRequest.model_validate(
        {
            "assignment": assignment(),
            "startOn": "2026-12-16",
            "timeZone": "Asia/Seoul",
            "capacityMode": mode,
            "examWeekPercent": 50 if mode == "AVAILABILITY" else None,
            **changes,
        }
    )


def suggestion(count=2):
    return {
        "milestones": [
            {
                "title": f"단계 {i}",
                "description": "내용",
                "tasks": [
                    {"title": f"업무 {j}", "description": "자료 정리"} for j in range(2)
                ],
            }
            for i in range(count)
        ]
    }


def llm_for(*responses):
    fake = FakeGemini(
        *(text_response(json.dumps(r, ensure_ascii=False)) for r in responses)
    )
    return LLMClient(client=fake, model="fake"), fake


@pytest.fixture
def client():
    settings = Settings(spring_service_token="test-service-token")
    app.dependency_overrides[get_settings] = lambda: settings
    yield TestClient(app)
    app.dependency_overrides.clear()


def test_extraction_requires_assignment_source():
    with pytest.raises(ValidationError):
        AssignmentExtractRequest.model_validate({})
    with pytest.raises(ValidationError):
        AssignmentExtractRequest.model_validate(
            {
                "files": [
                    {
                        "role": "RUBRIC",
                        "mimeType": "application/pdf",
                        "contentBase64": base64.b64encode(b"%PDF-1.4\n%%EOF").decode(),
                    }
                ]
            }
        )


def test_file_validation_and_multimodal_request(client):
    stream = BytesIO()
    Image.new("RGB", (4, 4), "white").save(stream, format="PNG")
    content = base64.b64encode(stream.getvalue()).decode()
    response_body = {
        "title": "보고서",
        "goal": None,
        "deadlineAt": None,
        "intermediateDeadlines": [],
        "deliverables": [],
        "rubricItems": [],
    }
    llm, fake = llm_for(response_body)
    app.dependency_overrides[get_llm_client] = lambda: llm
    payload = {
        "sourceText": "과제 안내",
        "files": [
            {"role": "RUBRIC", "mimeType": "image/png", "contentBase64": content},
            {
                "role": "ASSIGNMENT",
                "mimeType": "application/pdf",
                "contentBase64": base64.b64encode(b"%PDF-1.4\n%%EOF").decode(),
            },
        ],
    }
    result = client.post(
        "/internal/v1/assignment-extractions", json=payload, headers=AUTH
    )
    assert result.status_code == 200, result.text
    assert result.json()["result"] == response_body
    assert result.json()["promptVersion"] == "assignment_extract.v1"
    parts = fake.calls[0]["contents"]
    assert [p.inline_data.mime_type for p in parts if p.inline_data] == [
        "image/png",
        "application/pdf",
    ]
    payload["files"][0]["mimeType"] = "image/jpeg"
    assert (
        client.post(
            "/internal/v1/assignment-extractions", json=payload, headers=AUTH
        ).status_code
        == 400
    )


@pytest.mark.parametrize(
    "mime,data",
    [
        ("application/pdf", b"not a pdf"),
        ("image/png", b"bad"),
        ("application/pdf", b"%PDF-1.4 without end"),
    ],
)
def test_invalid_file_rejected(mime, data):
    with pytest.raises(ValidationError):
        AssignmentExtractRequest.model_validate(
            {
                "files": [
                    {
                        "role": "ASSIGNMENT",
                        "mimeType": mime,
                        "contentBase64": base64.b64encode(data).decode(),
                    }
                ]
            }
        )


def test_empty_model_extraction_rejected(client):
    empty = {
        "title": None,
        "goal": None,
        "deadlineAt": None,
        "intermediateDeadlines": [],
        "deliverables": [],
        "rubricItems": [],
    }
    llm, _ = llm_for(empty)
    app.dependency_overrides[get_llm_client] = lambda: llm
    response = client.post(
        "/internal/v1/assignment-extractions", json={"sourceText": "안내"}, headers=AUTH
    )
    assert response.status_code == 422
    assert response.json()["code"] == "EXTRACTION_FAILED"


def test_confirm_assignment_checks_deadlines_and_duplicate_ids(client):
    data = assignment()
    data.pop("id")
    data.pop("state")
    result = client.post(
        "/internal/v1/assignment-confirmations/validate", json=data, headers=AUTH
    )
    assert result.status_code == 200
    data["intermediateDeadlines"][0]["dueAt"] = data["deadlineAt"]
    with pytest.raises(ValidationError):
        AssignmentConfirm.model_validate(data)
    data = assignment()
    data.pop("id")
    data.pop("state")
    data["rubricItems"] *= 2
    with pytest.raises(ValidationError):
        AssignmentConfirm.model_validate(data)


async def test_plan_dates_and_rubrics_are_code_owned():
    request = plan_request()
    windows = plan_windows(request)
    assert [(w.start, w.end) for w in windows] == [
        (date(2026, 12, 16), date(2026, 12, 20)),
        (date(2026, 12, 21), date(2026, 12, 28)),
    ]
    llm, fake = llm_for(suggestion())
    plan = await suggest_plan(llm, request, prompt=PROMPT)
    assert plan.milestones[0].title == "자료 조사"
    assert plan.milestones[0].fixed_deadline
    assert (
        plan.milestones[0].tasks[-1].due_at.isoformat() == "2026-12-20T12:00:00+09:00"
    )
    assert (
        plan.milestones[-1].tasks[-1].due_at.isoformat() == "2026-12-28T18:00:00+09:00"
    )
    assert all(t.rubric_item_ids == ["3"] for m in plan.milestones for t in m.tasks)
    assert "2026-12" not in fake.calls[0]["contents"]
    edits = [
        {
            "position": m.position,
            "title": m.title,
            "startsOn": m.starts_on,
            "dueOn": m.due_on,
        }
        for m in plan.milestones
    ]
    confirmation = PlanConfirmation(plan=plan, request=request, milestones=edits)
    confirmed = confirm_plan(confirmation)
    assert confirmed.state == "CONFIRMED"
    assert (
        confirmed.milestones[-1].tasks[-1].due_at
        == plan.milestones[-1].tasks[-1].due_at
    )
    edits[0]["dueOn"] = date(2026, 12, 21)
    with pytest.raises(PlanConstraintError):
        confirm_plan(PlanConfirmation(plan=plan, request=request, milestones=edits))


async def test_model_cannot_assign_rubrics_or_dates():
    bad = suggestion()
    bad["milestones"][0]["tasks"][0]["rubricItemIds"] = ["999"]
    llm, fake = llm_for(bad, bad)
    with pytest.raises(ExtractionFailedError):
        await suggest_plan(llm, plan_request(), prompt=PROMPT)
    assert len(fake.calls) == 2


async def test_model_must_match_scheduled_slots():
    from app.nodes.plan_suggester import InvalidPlanSuggestion

    llm, _ = llm_for(suggestion(count=1))
    with pytest.raises(InvalidPlanSuggestion):
        await suggest_plan(llm, plan_request(), prompt=PROMPT)


def test_all_rubrics_are_distributed_by_code():
    from app.nodes.plan_suggester import rubric_slots

    data = assignment()
    data["rubricItems"] = [{"id": str(i), "title": f"항목 {i}"} for i in range(1, 51)]
    slots = rubric_slots(plan_request(assignment=data), 2)
    assert all(2 <= len(m) <= 4 for m in slots)
    assert {item for milestone in slots for task in milestone for item in task} == {
        str(i) for i in range(1, 51)
    }


async def test_no_rubric_uses_deliverables():
    data = assignment()
    data["rubricItems"] = []
    data["intermediateDeadlines"] = []
    request = plan_request(assignment=data)
    llm, _ = llm_for(suggestion(count=3))
    plan = await suggest_plan(llm, request, prompt=PROMPT)
    assert len(plan.milestones) == 3
    assert all(not t.rubric_item_ids for m in plan.milestones for t in m.tasks)


def test_impossible_deadlines_and_zone_rejected():
    with pytest.raises(ValidationError):
        plan_request(timeZone="Invalid/Zone")
    with pytest.raises(PlanConstraintError):
        plan_windows(plan_request(startOn="2026-12-29"))
    data = assignment()
    data["intermediateDeadlines"][0]["dueAt"] = "2026-12-29T12:00:00+09:00"
    with pytest.raises(PlanConstraintError):
        plan_windows(plan_request(assignment=data))


def advice(**changes):
    return MeetingAdviceRequest.model_validate(
        {
            "today": "2026-12-15",
            "lastMeetingOn": "2026-12-14",
            "policy": {
                "nearDays": 3,
                "meetingIntervalDays": 7,
                "onDeferred": True,
                "onBlocked": True,
                "onNearMilestone": True,
                "onNearDeadline": True,
                "onInterval": True,
                "onNoHistory": True,
            },
            "deferredDecisions": [],
            "blockedTasks": [],
            "openMilestones": [],
            "finalDueOn": None,
            "completedTaskCount": 2,
            "totalTaskCount": 5,
            **changes,
        }
    )


def test_meeting_advice_uses_only_known_facts():
    assert not advise_meeting(advice()).needs_meeting
    result = advise_meeting(
        advice(
            deferredDecisions=[{"id": "1", "text": "발표 순서"}],
            blockedTasks=[{"id": "2", "title": "자료 조사", "blocker": "자료 부족"}],
            openMilestones=[{"id": "3", "title": "초안", "dueOn": "2026-12-18"}],
            finalDueOn="2026-12-19",
            lastMeetingOn="2026-12-08",
        )
    )
    assert result.reasons == [
        "DEFERRED_DECISION",
        "BLOCKED_TASK",
        "NEAR_MILESTONE",
        "MEETING_INTERVAL",
    ]
    assert [a.reference_id for a in result.agenda] == ["1", "2", "3"]
    assert "5개 중 2개" in result.progress_summary
    assert advise_meeting(advice(finalDueOn="2026-12-18")).reasons == ["NEAR_DEADLINE"]
    with pytest.raises(ValidationError):
        advice(completedTaskCount=6)
    with pytest.raises(ValidationError):
        advice(lastMeetingOn="2026-12-16")


def readiness():
    return ReadinessRequest.model_validate(
        {
            "items": [
                {
                    "rubricItemId": "1",
                    "title": "자료",
                    "completedTaskCount": 0,
                    "totalTaskCount": 0,
                    "remainingTaskIds": [],
                },
                {
                    "rubricItemId": "2",
                    "title": "분석",
                    "completedTaskCount": 1,
                    "totalTaskCount": 2,
                    "remainingTaskIds": ["4"],
                },
                {
                    "rubricItemId": "3",
                    "title": "발표",
                    "completedTaskCount": 1,
                    "totalTaskCount": 1,
                    "remainingTaskIds": [],
                },
            ]
        }
    )


async def test_readiness_is_calculated_and_summary_is_grounded():
    request = readiness()
    assert [i.status for i in readiness_items(request)] == [
        "EMPTY",
        "INSUFFICIENT",
        "READY",
    ]
    llm, _ = llm_for({"focusRubricItemIds": ["2", "1"]})
    result = await summarize_readiness(llm, request, prompt=PROMPT)
    assert "2개 중 1개" in result.summary
    assert "연결된 업무가 없습니다" in result.summary
    assert "점수" not in result.summary
    llm, _ = llm_for({"focusRubricItemIds": ["999"]})
    with pytest.raises(ExtractionFailedError):
        await summarize_readiness(llm, request, prompt=PROMPT)


def test_readiness_validates_counts_and_requires_rubric_before_model(client):
    response = client.post(
        "/internal/v1/readiness-summaries", json={"items": []}, headers=AUTH
    )
    assert response.status_code == 409
    assert response.json()["code"] == "RUBRIC_REQUIRED"
    with pytest.raises(ValidationError):
        ReadinessRequest.model_validate(
            {
                "items": [
                    {
                        "rubricItemId": "1",
                        "title": "자료",
                        "completedTaskCount": 1,
                        "totalTaskCount": 2,
                        "remainingTaskIds": [],
                    }
                ]
            }
        )


def test_auth_and_provider_failure(client):
    assert client.post("/internal/v1/meeting-advice", json={}).status_code == 401
    llm = LLMClient(
        client=FakeGemini(RuntimeError("private provider detail")), model="fake"
    )
    app.dependency_overrides[get_llm_client] = lambda: llm
    response = client.post(
        "/internal/v1/assignment-extractions", json={"sourceText": "안내"}, headers=AUTH
    )
    assert response.status_code == 503
    assert "private" not in response.text


async def test_cancellation_propagates():
    class Cancelled:
        async def generate(self, **kwargs):
            raise asyncio.CancelledError()

    from app.nodes.assignment_extractor import run_assignment_extraction

    with pytest.raises(asyncio.CancelledError):
        await run_assignment_extraction(
            Cancelled(), AssignmentExtractRequest(sourceText="안내"), prompt=PROMPT
        )


def test_local_assignment_to_plan_and_readiness_flow(client):
    draft = {
        "title": "보고서",
        "goal": "조사 보고서 작성",
        "deadlineAt": "2026-12-30T18:00:00+09:00",
        "intermediateDeadlines": [],
        "deliverables": [{"title": "보고서", "description": None}],
        "rubricItems": [{"title": "근거", "points": 20, "criteria": None}],
    }
    llm, fake = llm_for(draft, suggestion(count=3), {"focusRubricItemIds": ["3"]})
    app.dependency_overrides[get_llm_client] = lambda: llm
    extracted = client.post(
        "/internal/v1/assignment-extractions",
        headers=AUTH,
        json={"sourceText": "보고서를 작성하고 근거를 제시합니다."},
    )
    assert extracted.status_code == 200
    confirmed_input = extracted.json()["result"]
    confirmed_input["deliverables"][0]["id"] = "2"
    confirmed_input["rubricItems"][0]["id"] = "3"
    confirmed_input["version"] = 1
    confirmed = client.post(
        "/internal/v1/assignment-confirmations/validate",
        headers=AUTH,
        json=confirmed_input,
    )
    assert confirmed.status_code == 200
    assignment_data = {**confirmed.json(), "id": "1", "state": "CONFIRMED"}
    request = {
        "assignment": assignment_data,
        "startOn": "2026-12-16",
        "timeZone": "Asia/Seoul",
        "capacityMode": "CALENDAR",
    }
    planned = client.post("/internal/v1/plan-suggestions", headers=AUTH, json=request)
    assert planned.status_code == 200, planned.text
    plan = planned.json()["result"]
    edits = [
        {k: m[k] for k in ("position", "title", "startsOn", "dueOn")}
        for m in plan["milestones"]
    ]
    finalized = client.post(
        "/internal/v1/plan-confirmations/validate",
        headers=AUTH,
        json={"plan": plan, "request": request, "milestones": edits},
    )
    assert finalized.status_code == 200, finalized.text
    assert finalized.json()["state"] == "CONFIRMED"
    readiness = client.post(
        "/internal/v1/readiness-summaries",
        headers=AUTH,
        json={
            "items": [
                {
                    "rubricItemId": "3",
                    "title": "근거",
                    "completedTaskCount": 1,
                    "totalTaskCount": 2,
                    "remainingTaskIds": ["4"],
                }
            ]
        },
    )
    assert readiness.status_code == 200
    assert readiness.json()["result"]["items"][0]["status"] == "INSUFFICIENT"
    assert len(fake.calls) == 3


async def test_exam_week_capacity_changes_schedule_without_moving_fixed_deadlines():
    data = assignment()
    data["intermediateDeadlines"] = []
    days = [
        {
            "memberId": "1",
            "on": f"2026-12-{day}",
            "availableMinutes": 120,
            "examWeek": day < 20,
        }
        for day in range(16, 24)
    ]
    request = plan_request(assignment=data, dailyAvailability=days)
    normal = plan_request(
        assignment=data, dailyAvailability=[{**d, "examWeek": False} for d in days]
    )
    assert [w.end for w in plan_windows(request)] != [
        w.end for w in plan_windows(normal)
    ]
    llm, _ = llm_for(suggestion(count=3))
    plan = await suggest_plan(llm, request, prompt=PROMPT)
    assert plan.capacity_mode == "AVAILABILITY"
    assert all(
        t.due_at.date().isoformat() in {d["on"] for d in days}
        for m in plan.milestones
        for t in m.tasks
    )
    fixed = plan_windows(plan_request(dailyAvailability=days))
    assert fixed[0].end == date(2026, 12, 20)
    assert fixed[0].fixed_at.isoformat() == "2026-12-20T12:00:00+09:00"


def test_insufficient_capacity_returns_documented_error(client):
    llm, fake = llm_for()
    app.dependency_overrides[get_llm_client] = lambda: llm
    response = client.post(
        "/internal/v1/plan-suggestions",
        headers=AUTH,
        json={
            "assignment": assignment(),
            "startOn": "2026-12-16",
            "timeZone": "Asia/Seoul",
            "capacityMode": "AVAILABILITY",
            "examWeekPercent": 50,
            "dailyAvailability": [],
        },
    )
    assert response.status_code == 422
    assert response.json()["code"] == "PLAN_WINDOW_TOO_SHORT"
    assert not fake.calls


def test_agenda_draft_and_explicit_meeting_policy(client):
    payload = {
        "today": "2026-12-15",
        "nearDays": 3,
        "deferredDecisions": [{"id": "1", "text": "발표 순서"}],
        "blockedTasks": [{"id": "2", "title": "자료 조사", "blocker": "자료 부족"}],
        "openMilestones": [{"id": "3", "title": "초안", "dueOn": "2026-12-18"}],
        "firstMeetingAfterPlanConfirmation": True,
    }
    response = client.post("/internal/v1/agenda-drafts", headers=AUTH, json=payload)
    assert response.status_code == 200
    assert [item["kind"] for item in response.json()["items"]] == [
        "DEFERRED_DECISION",
        "BLOCKED_TASK",
        "MILESTONE",
        "TASK_ALLOCATION",
    ]
    policy = advice().model_dump(by_alias=True)["policy"]
    policy.update(
        onDeferred=False,
        onBlocked=False,
        onNearMilestone=False,
        onNearDeadline=False,
        onInterval=False,
        onNoHistory=False,
    )
    result = advise_meeting(
        advice(
            policy=policy,
            lastMeetingOn=None,
            deferredDecisions=payload["deferredDecisions"],
        )
    )
    assert not result.needs_meeting and result.agenda
