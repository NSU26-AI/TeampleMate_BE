"""AI 서버 설정.

Spring의 @ConfigurationProperties에 해당한다. Settings()를 만들면 환경변수와
.env 파일에서 값을 읽어 채운다. 필드 이름의 대문자가 환경변수 이름이다.
(gemini_api_key ↔ GEMINI_API_KEY)

지금은 app/deps.py가 만들어 검토 API의 인증과 LLMClient 조립에 쓴다. SpringToolClient,
체크포인터를 조립할 때도 여기 값을 넘긴다.
"""

from pydantic import Field, SecretStr
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    """환경변수에서 읽는 설정. 키가 없어도 서버는 뜬다."""

    # .env에는 다른 항목이 함께 있을 수 있으므로 모르는 이름은 무시한다
    # 값을 비워 둔 환경변수는 설정하지 않은 것으로 보고 기본값을 쓴다
    # .env는 실행한 폴더 기준으로 찾으므로 ai/ 폴더에서 실행한다
    model_config = SettingsConfigDict(
        env_file=".env", extra="ignore", env_ignore_empty=True
    )

    # SecretStr: 출력하면 ****로 보인다. 실제 값은 .get_secret_value()로 꺼낸다
    # "X | None = None"은 없어도 되는 값 (Java의 Optional)
    gemini_api_key: SecretStr | None = None
    # 접속 문자열에 비밀번호가 들어 있어 repr에서 뺀다
    # (repr은 toString 같은 것. 단 model_dump()에는 값이 나오므로 설정을 통째로 로그에 남기지 않는다)
    database_url: str | None = Field(default=None, repr=False)
    # /internal/v1을 뺀 Spring 서버 주소
    spring_internal_base_url: str | None = None
    # AI 서버와 Spring이 서로를 부를 때 쓰는 토큰. 도구 API 호출에 싣고,
    # Spring이 보낸 검토 요청을 확인할 때도 이 값과 비교한다
    spring_service_token: SecretStr | None = None
    # 모델 이름은 이 한 곳에서만 정한다 (ai.md 7절)
    model_id: str = "gemini-3.5-flash-lite"

    # 임베딩 모델 이름. A·B 합의 전이라 기본값이 없다. 비어 있으면 임베딩 API는 503이다 (ai.md 7절)
    embedding_model: str | None = None

    # CLOVA Speech 장문 인식 (회의 녹음 전사). 콘솔의 Invoke URL과 Secret Key
    clova_speech_invoke_url: str | None = None
    clova_speech_secret: SecretStr | None = None

    # 녹음 처리 한도. 변환 후 길이가 넘으면 413 FILE_TOO_LARGE로 거절한다
    max_audio_seconds: int = 3600
    # 내려받는 원본 파일의 최대 크기(바이트). 기본 300MB
    max_download_bytes: int = 300 * 1024 * 1024
    # FFmpeg 실행 파일 경로. PATH에 있으면 기본값 그대로 쓴다
    ffmpeg_path: str = "ffmpeg"
    # 동시에 처리할 녹음 전사 수. 넘는 요청은 자리가 날 때까지 기다린다
    max_concurrent_transcribe: int = Field(default=2, ge=1)
