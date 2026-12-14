"""버전 파일(`<name>.v<N>.md`)로 관리하는 프롬프트 로더.

프롬프트(AI에게 주는 지시문)를 코드에 적지 않고 이 폴더의 .md 파일로 둔다.
고칠 때는 덮어쓰지 않고 v2, v3 파일을 새로 만든다. 그래야 "그때 어떤 지시문으로
돌았는지"를 알 수 있다 (ai.md 7절). DB 마이그레이션 파일과 같은 방식이다.

`__init__.py`는 폴더를 import할 수 있는 패키지로 만드는 파일이다.
예: 검토 에이전트의 review.v1.md, 고충 분류의 classify.v1.md, 단계 제안의 step_suggest.v1.md.
"""

from dataclasses import dataclass
from pathlib import Path

# 이 파일이 있는 폴더 = 프롬프트 파일을 두는 곳. __file__은 현재 파일의 경로
_PROMPT_DIR = Path(__file__).resolve().parent


class PromptNotFoundError(Exception):
    """지정한 이름·버전의 프롬프트 파일이 없다."""


@dataclass(frozen=True)
class Prompt:
    """프롬프트 본문과 실행 기록에 남길 버전 이름."""

    text: str
    prompt_version: str  # 예: "team_manager.v1"


def load_prompt(name: str, version: int, *, directory: Path = _PROMPT_DIR) -> Prompt:
    """지정한 버전만 읽는다. 없으면 다른 버전으로 대신하지 않고 거절한다.

    Args:
        name: 프롬프트 이름. 코드의 상수만 넘긴다(사용자 입력을 넣지 않는다)
        version: 버전 번호
        directory: 테스트에서 임시 폴더로 바꿀 때 쓴다

    Raises:
        PromptNotFoundError: 그 파일이 없음
    """
    prompt_version = f"{name}.v{version}"
    try:
        # Path의 / 연산자는 경로를 잇는다. 한글이 깨지지 않게 utf-8을 지정한다
        text = (directory / f"{prompt_version}.md").read_text(encoding="utf-8")
    except FileNotFoundError as error:
        raise PromptNotFoundError(prompt_version) from error
    return Prompt(text=text, prompt_version=prompt_version)
