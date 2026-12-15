import base64
import json
from io import BytesIO

import httpx
from google import genai
from google.genai import types
from PIL import Image

from app.llm.client import LLMClient
from app.nodes.timetable_parser import run_timetable_parse
from app.prompts import load_prompt
from app.schemas.timetable import TimetableParseRequest


async def test_timetable_image_reaches_sdk_as_inline_data():
    image = BytesIO()
    Image.new("RGB", (8, 8), "white").save(image, format="PNG")
    encoded = base64.b64encode(image.getvalue()).decode()
    event = {
        "title": "가짜 수업",
        "dayOfWeek": 1,
        "startTime": "09:00",
        "endTime": "10:30",
        "location": None,
    }
    calls = []

    def respond(request: httpx.Request) -> httpx.Response:
        calls.append(json.loads(request.content))
        return httpx.Response(
            200,
            json={
                "candidates": [
                    {
                        "content": {
                            "role": "model",
                            "parts": [{"text": json.dumps({"events": [event]})}],
                        },
                        "finishReason": "STOP",
                    }
                ]
            },
        )

    sdk = genai.Client(
        api_key="test-only",
        http_options=types.HttpOptions(
            async_client_args={"transport": httpx.MockTransport(respond)}
        ),
    )
    try:
        result = await run_timetable_parse(
            LLMClient(client=sdk, model="test-model"),
            TimetableParseRequest(mimeType="image/png", imageBase64=encoded),
            prompt=load_prompt("timetable_parse", 1),
        )
        assert result.events[0].model_dump(by_alias=True) == event
        assert len(calls) == 1
        parts = calls[0]["contents"][0]["parts"]
        inline = parts[0]["inlineData"]
        assert inline["mime_type"] == "image/png"
        assert base64.urlsafe_b64decode(inline["data"]) == image.getvalue()
        assert "text" in parts[1]
        assert calls[0]["generationConfig"]["responseMimeType"] == "application/json"
    finally:
        await sdk.aio.aclose()
