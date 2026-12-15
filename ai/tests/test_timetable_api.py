import base64
import json
import logging
from io import BytesIO

import pytest
from fastapi.testclient import TestClient
from google.genai import errors
from PIL import Image
from pydantic import ValidationError

from app.schemas.timetable import MAX_IMAGE_BYTES, TimetableParseRequest
from tests.fakes import FakeGemini, text_response

PATH = "/internal/v1/timetable-parses"
AUTH = {"Authorization": "Bearer test-service-token"}


def image_bytes(format="PNG"):
    stream = BytesIO()
    Image.new("RGB", (8, 8), "white").save(stream, format=format)
    return stream.getvalue()


def payload(format="PNG", **changes):
    return {
        "mimeType": "image/png" if format == "PNG" else "image/jpeg",
        "imageBase64": base64.b64encode(image_bytes(format)).decode(),
        **changes,
    }


def event(**changes):
    return {
        "title": "가짜 수업",
        "dayOfWeek": 1,
        "startTime": "09:00",
        "endTime": "10:30",
        "location": None,
        **changes,
    }


def reading(**changes):
    """모델(v2)이 돌려주는 눈금 위치 모양의 수업. event()와 같은 수업(09:00~10:30)이다."""
    return {
        "title": "가짜 수업",
        "dayOfWeek": 1,
        "location": None,
        "startHour": 9,
        "startFraction": 0.0,
        "heightInCells": 1.5,
        **changes,
    }


def answer(events=None):
    """모델 답. events는 reading() 모양이다. 서버가 분 계산을 해 event() 모양으로 바꿔 돌려준다."""
    return text_response(
        json.dumps({"events": [reading()] if events is None else events})
    )


@pytest.fixture
def client_factory():
    from app.config import Settings
    from app.deps import get_llm_client, get_settings
    from app.llm.client import LLMClient
    from app.main import app

    def make(fake):
        settings = Settings(spring_service_token="test-service-token")
        app.dependency_overrides[get_settings] = lambda: settings
        app.dependency_overrides[get_llm_client] = lambda: LLMClient(
            client=fake, model=settings.model_id
        )
        return TestClient(app)

    yield make
    app.dependency_overrides.clear()


def assert_error(response, status, code):
    assert response.status_code == status
    body = response.json()
    assert set(body) == {"code", "message", "requestId", "fieldErrors"}
    assert body["code"] == code
    assert body["requestId"] == response.headers["X-Request-Id"]


@pytest.mark.parametrize("format", ["PNG", "JPEG"])
def test_image_is_sent_inline_with_structured_output(client_factory, format):
    fake = FakeGemini(answer())
    body = payload(format)
    response = client_factory(fake).post(PATH, json=body, headers=AUTH)

    assert response.status_code == 200
    assert response.json() == {
        "events": [event()],
        "modelId": "gemini-3.5-flash-lite",
        "promptVersion": "timetable_parse.v2",
    }
    call = fake.calls[0]
    assert call["contents"][0].inline_data.data == base64.b64decode(body["imageBase64"])
    assert call["contents"][0].inline_data.mime_type == body["mimeType"]
    assert call["config"].temperature == 0
    assert call["config"].response_mime_type == "application/json"
    assert "tools" not in call or not call["tools"]
    assert "imageBase64" not in call["config"].system_instruction


def test_normalizes_order_and_exact_duplicates_without_merging_adjacent_classes(
    client_factory,
):
    first = event(title="첫 수업", endTime="10:00")
    next_class = event(title="다음 수업", startTime="10:00", endTime="11:00")
    tuesday = event(dayOfWeek=2)
    fake = FakeGemini(
        answer(
            [
                reading(dayOfWeek=2),
                reading(title="다음 수업", startHour=10, heightInCells=1),
                reading(title="첫 수업", heightInCells=1),
                reading(title="첫 수업", heightInCells=1),
            ]
        )
    )

    response = client_factory(fake).post(PATH, json=payload(), headers=AUTH)

    assert response.status_code == 200
    assert response.json()["events"] == [first, next_class, tuesday]


@pytest.mark.parametrize("token", [None, "Bearer wrong", "Basic test-service-token"])
def test_authentication_failure_does_not_call_model(client_factory, token):
    fake = FakeGemini(answer())
    response = client_factory(fake).post(
        PATH, json=payload(), headers={} if token is None else {"Authorization": token}
    )
    assert_error(response, 401, "UNAUTHENTICATED")
    assert fake.calls == []


@pytest.mark.parametrize(
    "changes",
    [
        {"imageBase64": ""},
        {"imageBase64": "not-base64!"},
        {"imageBase64": "é"},
        {"mimeType": "image/gif"},
        {"mimeType": "image/jpeg"},
        {"imageBase64": base64.b64encode(b"\x89PNG\r\n\x1a\nmalformed").decode()},
        {"imageUrl": "http://localhost/private"},
        {"userId": "7"},
    ],
)
def test_invalid_input_is_rejected_before_model_call(client_factory, changes):
    fake = FakeGemini(answer())
    response = client_factory(fake).post(PATH, json=payload(**changes), headers=AUTH)
    assert_error(response, 400, "VALIDATION_ERROR")
    assert fake.calls == []


def test_oversized_decoded_image_is_rejected():
    data = base64.b64encode(b"x" * (MAX_IMAGE_BYTES + 1)).decode()
    with pytest.raises(ValidationError):
        TimetableParseRequest(mimeType="image/png", imageBase64=data)


def test_animated_image_is_rejected(client_factory):
    stream = BytesIO()
    Image.new("RGB", (8, 8), "white").save(
        stream,
        format="PNG",
        save_all=True,
        append_images=[Image.new("RGB", (8, 8), "black")],
    )
    fake = FakeGemini(answer())
    response = client_factory(fake).post(
        PATH,
        json=payload(imageBase64=base64.b64encode(stream.getvalue()).decode()),
        headers=AUTH,
    )
    assert_error(response, 400, "VALIDATION_ERROR")
    assert fake.calls == []


def test_decompression_bomb_is_rejected(client_factory, monkeypatch):
    monkeypatch.setattr(Image, "MAX_IMAGE_PIXELS", 32)
    fake = FakeGemini(answer())
    response = client_factory(fake).post(PATH, json=payload(), headers=AUTH)
    assert_error(response, 400, "VALIDATION_ERROR")
    assert fake.calls == []


def test_empty_content_is_not_a_success_or_a_format_retry(client_factory):
    fake = FakeGemini(answer([]))
    response = client_factory(fake).post(PATH, json=payload(), headers=AUTH)
    assert_error(response, 422, "NO_VALID_CONTENT")
    assert len(fake.calls) == 1


@pytest.mark.parametrize(
    "events",
    [
        [reading(dayOfWeek=0)],
        [reading(dayOfWeek=8)],
        [reading(dayOfWeek=True)],
        [reading(startHour=9.5)],  # 시는 정수여야 한다
        [reading(startHour=24)],
        [reading(startFraction=1.0)],  # 비율은 1 미만(1이면 다음 선이므로 hour를 올려 적어야 한다)
        [reading(startFraction=-0.1)],
        [reading(heightInCells=0)],  # 높이가 0이면 종료가 시작과 같다
        [reading(heightInCells=-1)],  # 종료가 시작보다 앞이다
        [reading(startHour=23, heightInCells=2)],  # 종료가 하루를 넘는다
        [reading(title="  ")],
        [reading(location="  ")],
        [reading(), reading(title="겹친 수업", startHour=10, heightInCells=1)],
        [reading(kind="CLASS")],
    ],
)
def test_invalid_model_output_is_retried_once_then_fails(client_factory, events):
    fake = FakeGemini(answer(events), answer(events))
    response = client_factory(fake).post(PATH, json=payload(), headers=AUTH)
    assert_error(response, 422, "EXTRACTION_FAILED")
    assert len(fake.calls) == 2


def test_format_retry_reuses_same_image_and_recovers(client_factory):
    fake = FakeGemini(text_response("not json"), answer())
    response = client_factory(fake).post(PATH, json=payload(), headers=AUTH)
    assert response.status_code == 200
    assert len(fake.calls) == 2
    assert fake.calls[0]["contents"] == fake.calls[1]["contents"]


def test_input_and_model_content_are_not_logged_or_returned_on_failure(
    client_factory, caplog
):
    caplog.set_level(logging.DEBUG)
    body = payload()
    secret = "비공개-수업명-표식"
    fake = FakeGemini(
        answer([reading(title=secret, heightInCells=-1)]),
        answer([reading(title=secret, heightInCells=-1)]),
    )
    response = client_factory(fake).post(PATH, json=body, headers=AUTH)
    assert_error(response, 422, "EXTRACTION_FAILED")
    for private in (secret, body["imageBase64"]):
        assert private not in response.text
        assert private not in caplog.text
    assert body["imageBase64"] not in repr(TimetableParseRequest(**body))


def test_provider_failure_does_not_expose_provider_message(client_factory, caplog):
    caplog.set_level(logging.DEBUG)
    secret = "비공개-수업명-오류-표식"
    fake = FakeGemini(errors.ServerError(500, {"error": {"message": secret}}))
    response = client_factory(fake).post(PATH, json=payload(), headers=AUTH)
    assert_error(response, 503, "DEPENDENCY_UNAVAILABLE")
    assert secret not in response.text
    assert secret not in caplog.text
    assert "timetable_parse_failed" in caplog.text


def test_success_log_contains_versions_without_class_content(client_factory, caplog):
    caplog.set_level(logging.INFO)
    secret = "비공개-수업명-성공-표식"
    fake = FakeGemini(answer([reading(title=secret)]))
    response = client_factory(fake).post(PATH, json=payload(), headers=AUTH)
    assert response.status_code == 200
    assert "timetable_parse.v2" in caplog.text
    assert secret not in caplog.text
