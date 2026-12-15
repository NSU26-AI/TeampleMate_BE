import pytest
from app.config import Settings
from app.deps import get_llm_client, get_settings
from app.main import app
from fastapi.testclient import TestClient

PATH = "/internal/v1/agenda-drafts"
AUTH = {"Authorization": "Bearer test-service-token"}


@pytest.fixture
def client():
    settings = Settings(spring_service_token="test-service-token")
    app.dependency_overrides[get_settings] = lambda: settings

    def no_model():
        raise AssertionError("안건 초안 계산은 모델을 호출하지 않습니다")

    app.dependency_overrides[get_llm_client] = no_model
    try:
        yield TestClient(app)
    finally:
        app.dependency_overrides.clear()


def payload():
    return {
        "today": "2026-12-15",
        "nearDays": 3,
        "deferredDecisions": [{"id": "1", "text": "발표 순서"}],
        "blockedTasks": [{"id": "2", "title": "자료 조사", "blocker": "자료 부족"}],
        "openMilestones": [
            {"id": "3", "title": "초안", "dueOn": "2026-12-18"},
            {"id": "4", "title": "발표", "dueOn": "2026-12-19"},
        ],
    }


def test_agenda_uses_only_relevant_sources(client):
    response = client.post(PATH, headers=AUTH, json=payload())
    assert response.status_code == 200
    items = response.json()["items"]
    assert [(item["kind"], item["referenceId"]) for item in items] == [
        ("DEFERRED_DECISION", "1"),
        ("BLOCKED_TASK", "2"),
        ("MILESTONE", "3"),
    ]
    assert all(item["text"].strip() for item in items)


def test_empty_agenda_and_authentication(client):
    body = {
        **payload(),
        "deferredDecisions": [],
        "blockedTasks": [],
        "openMilestones": [],
    }
    assert client.post(PATH, json=body).status_code == 401
    response = client.post(PATH, headers=AUTH, json=body)
    assert response.status_code == 200
    assert response.json() == {"items": []}


@pytest.mark.parametrize(
    "changes",
    [
        {"nearDays": -1},
        {"deferredDecisions": [{"id": "1", "text": "가"}, {"id": "1", "text": "나"}]},
        {"blockedTasks": [{"id": "2", "title": "자료 조사", "blocker": ""}]},
    ],
)
def test_invalid_agenda_sources_are_rejected(client, changes):
    response = client.post(PATH, headers=AUTH, json={**payload(), **changes})
    assert response.status_code == 400
    assert response.json()["code"] == "VALIDATION_ERROR"
