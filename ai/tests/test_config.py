"""설정(Settings) 테스트. 대상 모듈은 app.config다.

Settings는 pydantic-settings 클래스로, 환경변수와 .env를 읽어 필드에 채운다
(Spring의 @ConfigurationProperties와 비슷). `_env_file=None`은 .env를 읽지 말라는 뜻이다.
환경변수는 conftest.py의 설정_격리 픽스처가 테스트마다 비워 둔다.
"""

from pathlib import Path

import pytest
from pydantic import SecretStr


def test_모델_기본값() -> None:
    """모델 ID를 지정하지 않으면 기본값은 gemini-3.5-flash-lite다.

    막는 사고: 환경변수를 빠뜨린 배포가 모델 없이, 또는 의도하지 않은 모델로 호출하는 것.
    """
    from app.config import Settings

    settings = Settings(_env_file=None)

    assert settings.model_id == "gemini-3.5-flash-lite"


def test_GEMINI_API_KEY_환경변수를_읽는다(monkeypatch: pytest.MonkeyPatch) -> None:
    """환경변수 GEMINI_API_KEY의 값이 gemini_api_key에 SecretStr로 담긴다.

    막는 사고: .env.example에 안내한 이름과 설정 필드 이름이 달라 키가 조용히 비는 것.
    """
    from app.config import Settings

    monkeypatch.setenv("GEMINI_API_KEY", "test-gemini-key-not-real")

    settings = Settings(_env_file=None)

    assert isinstance(settings.gemini_api_key, SecretStr)
    assert settings.gemini_api_key.get_secret_value() == "test-gemini-key-not-real"


def test_비밀값이_repr에_없다() -> None:
    """Gemini 키와 Spring 서비스 토큰은 repr과 str에 드러나지 않는다.

    repr()/str()은 객체를 문자열로 바꾸는 함수다(Java의 toString()). SecretStr는 이때 값을
    가려 주고, get_secret_value()로만 원래 값을 꺼낸다.
    막는 사고: 설정 객체를 로그에 찍었다가 키와 토큰이 노출되는 것.
    """
    from app.config import Settings

    api_key = "test-gemini-key-not-real"
    service_token = "test-service-token-value"

    settings = Settings(
        _env_file=None,
        gemini_api_key=api_key,
        spring_service_token=service_token,
    )

    for text in (repr(settings), str(settings)):
        assert api_key not in text
        assert service_token not in text
    # 값이 버려진 것이 아니라 SecretStr로 감싸져 있어야 한다
    assert isinstance(settings.gemini_api_key, SecretStr)
    assert isinstance(settings.spring_service_token, SecretStr)
    assert settings.gemini_api_key.get_secret_value() == api_key
    assert settings.spring_service_token.get_secret_value() == service_token


def test_database_url은_repr에_없다() -> None:
    """접속 문자열에는 비밀번호가 들어 있으므로 repr과 str에 드러나지 않는다.

    막는 사고: DB 비밀번호가 로그에 남는 것. 반대로 가리려다 타입이나 값을 바꿔
    접속이 깨지는 것.
    """
    from app.config import Settings

    database_url = "postgresql://user:test-db-password@localhost:5432/teamplemate"

    settings = Settings(_env_file=None, database_url=database_url)

    for text in (repr(settings), str(settings)):
        assert "test-db-password" not in text
    # 타입은 그대로 str이고 값도 유지된다
    assert settings.database_url == database_url


def test_env_파일을_읽는다() -> None:
    """작업 폴더의 .env를 읽고, Settings에 없는 항목이 있어도 실패하지 않는다.

    막는 사고: 로컬 개발의 .env가 무시되거나, 다른 서비스용 항목이 섞여 있다는 이유로
    서버가 뜨지 않는 것.
    """
    from app.config import Settings

    # 작업 폴더는 conftest의 픽스처가 임시 폴더로 바꿔 둔다
    Path(".env").write_text(
        "MODEL_ID=test-model\nUNRELATED_KEY=1\n", encoding="utf-8"
    )

    settings = Settings()

    assert settings.model_id == "test-model"


# 값을 비워 볼 설정 항목. 환경변수 방식과 .env 방식 테스트가 함께 쓴다
_EMPTY_NAMES = [
    "GEMINI_API_KEY",
    "DATABASE_URL",
    "SPRING_INTERNAL_BASE_URL",
    "SPRING_SERVICE_TOKEN",
    "MODEL_ID",
]


def _assert_defaults(settings: object) -> None:
    """아무것도 설정하지 않았을 때의 기대값을 한 번에 확인하는 도우미."""
    assert settings.gemini_api_key is None
    assert settings.database_url is None
    assert settings.spring_internal_base_url is None
    assert settings.spring_service_token is None
    assert settings.model_id == "gemini-3.5-flash-lite"


def test_빈_환경변수는_기본값이다(monkeypatch: pytest.MonkeyPatch) -> None:
    """값을 비워 둔 환경변수는 설정하지 않은 것과 같다.

    monkeypatch.setenv는 이 테스트 동안만 환경변수를 설정한다.
    막는 사고: docker compose 등에서 `이름=`으로 넘어온 빈 문자열이 진짜 값으로 쓰이는 것
    (빈 API 키로 호출, 빈 모델 ID).
    """
    from app.config import Settings

    for name in _EMPTY_NAMES:
        monkeypatch.setenv(name, "")

    _assert_defaults(Settings(_env_file=None))


def test_env_파일의_빈_값은_기본값이다() -> None:
    """.env에 `이름=`만 적어 둔 항목도 기본값이다.

    막는 사고: 예시 .env를 복사해 값을 비워 둔 채 실행했을 때 빈 문자열이 설정되는 것.
    """
    from app.config import Settings

    Path(".env").write_text(
        "".join(f"{name}=\n" for name in _EMPTY_NAMES), encoding="utf-8"
    )

    _assert_defaults(Settings())
