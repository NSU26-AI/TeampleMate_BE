"""프롬프트 버전 로더(load_prompt) 테스트.

파일 이름은 `<name>.v<N>.md`이고 UTF-8이다. 내용을 바꿀 때는 덮어쓰지 않고
새 버전 파일을 만든다. 테스트는 임시 폴더를 directory로 넘긴다.
"""

# 대상 모듈은 app.prompts의 load_prompt다. 실제 프롬프트 파일이 아니라 임시 파일로 검증한다
import inspect
from pathlib import Path

import pytest

# 이름이 같은 두 버전의 본문. 앞뒤 공백 처리는 요구사항에 없어 넣지 않는다
_V1 = "# 답장 분류\n답장을 네 가지 중 하나로 분류한다."
_V2 = "# 답장 분류\n답장을 분류하고 확신이 없으면 되묻는다."


def _write(directory: Path, filename: str, text: str) -> None:
    """테스트용 프롬프트 파일을 만든다. 바이트로 써서 OS 기본 인코딩의 영향을 받지 않는다."""
    (directory / filename).write_bytes(text.encode("utf-8"))


@pytest.fixture
def 프롬프트_폴더(tmp_path: Path) -> Path:
    """reply.v1.md와 reply.v2.md가 든 임시 폴더를 만드는 픽스처.

    테스트 함수의 인자 이름이 픽스처 이름과 같으면 pytest가 반환값을 넣어 준다(의존성 주입).
    """
    directory = tmp_path / "prompts"
    directory.mkdir()
    _write(directory, "reply.v1.md", _V1)
    _write(directory, "reply.v2.md", _V2)
    return directory


@pytest.mark.parametrize(("version", "expected"), [(1, _V1), (2, _V2)])
def test_지정한_버전의_본문과_버전_이름을_읽는다(
    프롬프트_폴더: Path, version: int, expected: str
) -> None:
    """v1과 v2를 각각 읽고, prompt_version은 `<name>.v<N>`이다.

    막는 사고: 지정하지 않은 버전이 읽히거나, 실행 기록에 남길 버전 이름이 틀려 어떤 프롬프트로
    판단했는지 추적하지 못하는 것.
    """
    from app.prompts import load_prompt

    prompt = load_prompt("reply", version, directory=프롬프트_폴더)

    assert prompt.text == expected
    assert prompt.prompt_version == f"reply.v{version}"


def test_새_버전을_추가해도_이전_버전은_그대로다(프롬프트_폴더: Path) -> None:
    """새 버전 파일을 만든 뒤에도 앞서 지정한 버전은 같은 본문을 돌려준다.

    막는 사고: 로더가 "최신 파일"을 골라서, 새 프롬프트를 추가만 해도 기존 동작(시연 재현성)이
    바뀌는 것.
    """
    from app.prompts import load_prompt

    before = load_prompt("reply", 1, directory=프롬프트_폴더)
    _write(프롬프트_폴더, "reply.v3.md", "세 번째 버전")
    after = load_prompt("reply", 1, directory=프롬프트_폴더)

    assert after.text == before.text == _V1
    assert after.prompt_version == "reply.v1"


@pytest.mark.parametrize(
    ("name", "version"),
    [
        pytest.param("unknown", 1, id="없는_이름"),
        pytest.param("reply", 3, id="없는_버전"),
    ],
)
def test_없는_이름이나_버전은_거절한다(
    프롬프트_폴더: Path, name: str, version: int
) -> None:
    """없는 이름·버전은 PromptNotFoundError다. 다른 버전으로 대신하지 않는다.

    막는 사고: 파일이 없을 때 조용히 다른 프롬프트나 빈 지시로 LLM을 호출하는 것.
    """
    from app.prompts import PromptNotFoundError, load_prompt

    with pytest.raises(PromptNotFoundError):
        load_prompt(name, version, directory=프롬프트_폴더)


def test_버전_번호가_앞부분만_같은_파일은_읽지_않는다(프롬프트_폴더: Path) -> None:
    """v10만 있을 때 v1을 요청하면 PromptNotFoundError다.

    막는 사고: 접두사 검색(summary.v1*)으로 v10이 v1 대신 읽히는 것.
    """
    from app.prompts import PromptNotFoundError, load_prompt

    _write(프롬프트_폴더, "summary.v10.md", "열 번째 버전")

    with pytest.raises(PromptNotFoundError):
        load_prompt("summary", 1, directory=프롬프트_폴더)


def test_기본_폴더는_app_prompts_패키지_폴더다() -> None:
    """directory를 생략하면 작업 폴더와 무관하게 app/prompts 폴더에서 찾는다.

    inspect.signature로 함수 선언의 기본값을 직접 꺼내 확인한다(Java의 리플렉션).
    막는 사고: 서버를 다른 작업 폴더에서 실행하면 프롬프트를 찾지 못하는 것.
    """
    import app.prompts
    from app.prompts import load_prompt

    default = inspect.signature(load_prompt).parameters["directory"].default

    assert isinstance(default, Path)
    assert default.is_absolute()
    assert default.resolve() == Path(app.prompts.__file__).resolve().parent
