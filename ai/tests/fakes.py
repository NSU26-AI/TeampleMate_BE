"""테스트용 가짜 객체. 네트워크를 호출하지 않는다.

app.llm.client.LLMClient가 쓰는 OpenAI SDK(AsyncOpenAI)를 대신한다. LLMClient는
생성자로 SDK 객체를 받으므로(생성자 주입) 테스트는 FakeOpenAI를 넣으면 된다.
test_llm_generate.py, test_llm_choose_tool.py, test_review_schema.py가 쓴다.
테스트는 "모델이 이렇게 답했다면"을 FakeResponse로 정해 두고, LLMClient가 무엇을 넘겨
호출했는지(calls)와 그 답을 어떻게 처리했는지를 확인한다.
"""

from dataclasses import dataclass, field
from typing import Any


@dataclass
class FakeResponse:
    """Responses API 응답 중 클라이언트가 읽는 부분만 흉내 낸다.

    @dataclass는 필드 선언만으로 생성자를 만들어 준다(Java의 record와 비슷하다).
    output_text는 구조화 출력의 JSON 문자열, status는 완료 여부, output은 도구 선택을
    읽을 때 쓴다.
    """

    output_text: str = ""
    status: str = "completed"
    # SDK의 output 항목 객체(ResponseFunctionToolCall 등) 목록
    # 가변 객체 기본값은 객체마다 새로 만들어야 해서 default_factory를 쓴다
    output: list[Any] = field(default_factory=list)


class FakeResponses:
    """준비한 결과를 순서대로 돌려주고 호출 인자를 기록한다.

    results에 예외 객체를 넣으면 그 차례의 호출에서 던진다(통신 오류 재현용).
    """

    def __init__(self, results: list[FakeResponse | Exception]) -> None:
        self._results = list(results)
        self.calls: list[dict[str, Any]] = []

    async def create(self, **kwargs: Any) -> FakeResponse:
        """SDK의 responses.create 대역. kwargs(이름 붙은 인자 전체)를 그대로 기록한다.

        async def라서 진짜 SDK처럼 await로 불러야 한다.
        """
        self.calls.append(kwargs)
        # 준비한 응답보다 많이 호출하면 여기서 테스트가 실패한다
        if not self._results:
            raise AssertionError("준비한 응답보다 많이 호출했습니다")
        result = self._results.pop(0)
        if isinstance(result, Exception):
            raise result
        return result


class FakeOpenAI:
    """AsyncOpenAI 대신 주입한다. `responses.create`만 지원한다.

    *results는 Java의 가변 인자(...)와 같다. 적은 순서가 곧 호출별 응답이다.
    """

    def __init__(self, *results: FakeResponse | Exception) -> None:
        self.responses = FakeResponses(list(results))

    @property
    def calls(self) -> list[dict[str, Any]]:
        """지금까지의 호출 인자 목록. @property라 괄호 없이 fake.calls로 읽는다."""
        return self.responses.calls
