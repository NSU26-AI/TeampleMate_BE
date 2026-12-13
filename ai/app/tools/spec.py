"""도구 선택에 쓰는 자료 구조.

AI 코드를 읽을 때 가장 먼저 볼 파일이다. 아래 세 가지 "값 객체"가 파일들 사이를 오간다.

    ToolSpec    우리가 AI에게 "이런 도구를 쓸 수 있어"라고 알려주는 설명서
    ToolCall    AI가 "이 도구를 이 값으로 불러줘"라고 고른 결과
    ToolChoice  AI의 한 번의 응답 전체 (고른 도구 + 응답 원본)

흐름: ToolSpec → LLMClient.choose_tool(app/llm/client.py) → ToolChoice
      → 팀 매니저 그래프(app/graphs/team_manager.py)가 ToolCall을 실행

`@dataclass(frozen=True)`는 Java의 record와 비슷하다. 생성자를 자동으로 만들어 주고,
만든 뒤에는 필드를 바꿀 수 없다.
"""

from dataclasses import dataclass
from typing import Any

from pydantic import BaseModel


@dataclass(frozen=True)
class ToolSpec:
    """LLM에 노출할 도구 정의."""

    # args_model의 docstring은 인자 JSON Schema의 description으로 모델에게 전송되므로
    # 모델이 읽을 문장만 쓴다. runId·roomId는 SpringToolClient가 실행 컨텍스트에서
    # 채우므로 args_model 필드로 넣지 않는다.

    # 도구 이름. Spring 주소 /internal/v1/tools/{name}의 {name}과 같아야 한다
    name: str
    # AI가 "언제 이 도구를 쓸지" 판단할 때 읽는 설명 (프롬프트의 일부다)
    description: str
    # 도구 인자의 형식. Spring의 요청 DTO에 해당하는 Pydantic 클래스를 넣는다.
    # type[BaseModel]은 객체가 아니라 "클래스 자체"를 받는다는 뜻 (Java의 Class<T>)
    args_model: type[BaseModel]
    # 실행 한도를 셀 때 쓰며 모델에는 보내지 않는다
    # True면 데이터를 바꾸는 도구 (메시지 보내기, 투표 만들기 등)
    is_write: bool


@dataclass(frozen=True)
class ToolCall:
    """모델이 고른 도구 호출. 인자는 아직 args_model로 검증하지 않은 상태다."""

    # AI가 고른 도구 이름. 우리가 알려주지 않은 이름을 고를 수도 있어 그래프가 다시 확인한다
    name: str
    # AI가 채운 인자 값. 형식 검사 전이라 믿으면 안 된다
    args: dict[str, Any]
    # 모델이 붙인 호출 번호. 결과를 돌려줄 때 "이 호출의 답"이라고 짝을 맞추는 데 쓴다.
    # 모델이 번호를 주지 않으면 빈 문자열이다
    call_id: str


@dataclass(frozen=True)
class ToolChoice:
    """도구 선택 결과. 도구를 고르지 않으면 call은 None이다."""

    # None이면 AI가 "더 할 일이 없다"고 판단한 것이다 → 실행을 끝낸다
    call: ToolCall | None
    # 다음 요청의 입력에 그대로 이어 붙일 응답 항목 (Gemini의 Content 모양 dict)
    # 서버가 대화를 기억하지 않으므로 지난 대화를 우리가 직접 들고 있어야 한다
    output_items: list[dict[str, Any]]
