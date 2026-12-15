"""테스트 공통 픽스처.

conftest.py는 pytest가 이름으로 찾아 자동으로 읽는 파일이라 테스트가 import하지 않는다.
픽스처(fixture)는 테스트 앞뒤에 실행되는 준비 코드다(JUnit의 @BeforeEach/@AfterEach에 해당).
여기 있는 픽스처는 app.config.Settings가 개발자 PC의 설정을 읽지 못하게 격리한다.
"""

import os
from pathlib import Path

import pytest

# Settings가 읽는 환경변수 이름 (pydantic-settings는 대소문자를 구분하지 않는다)
_SETTINGS_ENV_NAMES = {
    "GEMINI_API_KEY",
    "DATABASE_URL",
    "SPRING_INTERNAL_BASE_URL",
    "SPRING_SERVICE_TOKEN",
    "MODEL_ID",
    "EMBEDDING_MODEL",
    "CLOVA_SPEECH_INVOKE_URL",
    "CLOVA_SPEECH_SECRET",
    "MAX_AUDIO_SECONDS",
    "MAX_DOWNLOAD_BYTES",
    "FFMPEG_PATH",
    "MAX_CONCURRENT_TRANSCRIBE",
}


@pytest.fixture(autouse=True)
def 설정_격리(monkeypatch: pytest.MonkeyPatch, tmp_path: Path) -> None:
    """개발자의 환경변수와 작업 폴더의 .env가 테스트 결과를 바꾸지 않게 한다.

    autouse=True라서 테스트가 인자로 요청하지 않아도 모든 테스트 앞에서 실행된다.
    monkeypatch(pytest 내장)로 바꾼 환경변수와 작업 폴더는 테스트가 끝나면 원래대로 돌아간다.
    tmp_path(pytest 내장)는 테스트마다 새로 만드는 빈 폴더다.

    막는 사고: 개발자 PC에 진짜 GEMINI_API_KEY나 .env가 있을 때만 결과가 달라지거나,
    테스트가 실제 접속 정보를 쓰는 것.
    """
    # list()로 복사해서 돈다. 순회 중에 os.environ에서 항목을 지우기 때문이다
    for name in list(os.environ):
        if name.upper() in _SETTINGS_ENV_NAMES:
            monkeypatch.delenv(name)
    # Settings는 현재 작업 폴더의 .env를 읽으므로 .env가 없는 폴더로 옮긴다
    monkeypatch.chdir(tmp_path)
