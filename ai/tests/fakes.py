"""테스트용 가짜 객체. 네트워크를 호출하지 않는다.

app.llm.client.LLMClient가 쓰는 Google SDK 객체(google.genai.Client)를 대신한다. LLMClient는
생성자로 SDK 객체를 받으므로(생성자 주입) 테스트는 FakeGemini를 넣으면 된다.
test_llm_generate.py, test_llm_choose_tool.py, test_review_schema.py, test_reviewer.py,
test_review_api.py가 쓴다.

테스트는 "모델이 이렇게 답했다면"을 gemini_response()로 정해 두고, LLMClient가 무엇을 넘겨
호출했는지(calls)와 그 답을 어떻게 처리했는지를 확인한다. 응답은 흉내 객체가 아니라 SDK의
실제 타입(types.GenerateContentResponse)으로 만든다. 그래야 필드 이름이나 enum을 잘못 읽는
구현이 테스트를 통과하지 못한다.

Gemini 응답의 모양
    response.candidates[0].finish_reason   왜 끝났는지 (STOP만 정상 완료)
    response.candidates[0].content         role="model"과 parts 목록
    part                                   text(문장), thought=True(추론), function_call(도구 호출) 등
"""

from typing import Any

from google.genai import types


def gemini_response(
    *parts: dict[str, Any],
    finish_reason: str | None = "STOP",
    role: str | None = "model",
) -> types.GenerateContentResponse:
    """후보(candidate) 1개짜리 응답을 만든다.

    Args:
        *parts: 서버 JSON 모양의 part들. 예: {"text": "..."}, {"function_call": {...}}
        finish_reason: 종료 사유. None이면 서버가 사유를 주지 않은 응답
        role: content의 role. None이면 role이 빠진 응답

    Returns:
        SDK의 실제 응답 객체
    """
    content: dict[str, Any] = {"parts": list(parts)}
    if role is not None:
        content["role"] = role
    candidate: dict[str, Any] = {"content": content}
    if finish_reason is not None:
        candidate["finish_reason"] = finish_reason
    return types.GenerateContentResponse.model_validate({"candidates": [candidate]})


def text_response(
    text: str, *, finish_reason: str | None = "STOP"
) -> types.GenerateContentResponse:
    """글 part 하나만 있는 응답. 구조화 출력의 JSON 문자열도 이 모양으로 온다."""
    return gemini_response({"text": text}, finish_reason=finish_reason)


class FakeModels:
    """준비한 결과를 순서대로 돌려주고 호출 인자를 기록한다.

    results에 예외 객체를 넣으면 그 차례의 호출에서 던진다(통신 오류 재현용).
    """

    def __init__(
        self, results: list[types.GenerateContentResponse | Exception]
    ) -> None:
        self._results = list(results)
        self.calls: list[dict[str, Any]] = []

    async def generate_content(
        self, *, model: str, contents: Any, config: Any = None
    ) -> types.GenerateContentResponse:
        """SDK의 client.aio.models.generate_content 대역.

        진짜 SDK와 같이 model, contents, config만 이름을 붙여 받는다. 다른 인자를 넘기면
        여기서 TypeError가 난다. async def라서 진짜 SDK처럼 await로 불러야 한다.
        """
        self.calls.append({"model": model, "contents": contents, "config": config})
        # 준비한 응답보다 많이 호출하면 여기서 테스트가 실패한다
        if not self._results:
            raise AssertionError("준비한 응답보다 많이 호출했습니다")
        result = self._results.pop(0)
        if isinstance(result, Exception):
            raise result
        return result


class FakeAio:
    """SDK의 client.aio(비동기 API 묶음) 대역. models만 지원한다."""

    def __init__(self, models: FakeModels) -> None:
        self.models = models


class FakeGemini:
    """google.genai.Client 대신 주입한다. `aio.models.generate_content`만 지원한다.

    동기 API(client.models)나 대화를 서버에 두는 API(chats, caches, files 등)를 쓰면
    속성이 없어 실패한다.

    *results는 Java의 가변 인자(...)와 같다. 적은 순서가 곧 호출별 응답이다.
    """

    def __init__(
        self, *results: types.GenerateContentResponse | Exception
    ) -> None:
        self.aio = FakeAio(FakeModels(list(results)))

    @property
    def calls(self) -> list[dict[str, Any]]:
        """지금까지의 호출 인자 목록. @property라 괄호 없이 fake.calls로 읽는다."""
        return self.aio.models.calls
