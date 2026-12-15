"""회의 녹음 전사(POST /internal/v1/meetings/transcribe) 테스트 (이슈 #81).

    Spring → 토큰 확인 → 내려받기(가짜 서버) → FFmpeg 변환 → CLOVA(가짜) → TranscribeResponse

외부 호출은 httpx.MockTransport로 대신한다(녹음 서버와 CLOVA 모두). 임시 파일이 지워지는지는
work_root를 pytest의 tmp_path로 줘서 확인한다. FFmpeg 실제 변환은 ffmpeg가 있을 때만 돈다.
"""

import asyncio
import logging
import shutil
import wave
from collections.abc import Iterator
from pathlib import Path
from typing import Any

import httpx
import pytest
from fastapi.testclient import TestClient

from app.llm import audio
from app.llm.stt import ClovaSpeechClient, SttFailedError
from app.nodes.meeting_transcribe import (
    NoSpeechError,
    TranscribeLimits,
    run_meeting_transcription,
)

_PATH = "/internal/v1/meetings/transcribe"
_TOKEN = "test-service-token"
_AUTH = {"Authorization": f"Bearer {_TOKEN}"}
_AUDIO_URL = "https://r2.example.test/recordings/abc?X-Signature=secret-signature"
_CLOVA_URL = "https://clova.example.test/recognizer/upload"
_LIMITS = TranscribeLimits(max_download_bytes=1024 * 1024, max_audio_seconds=60)

_CLOVA_OK = {
    "result": "COMPLETED",
    "segments": [
        {"start": 3000, "end": 4000, "text": " 두 번째 발언 ", "speaker": {"label": "2"}},
        {"start": 0, "end": 2500, "text": "첫 발언", "speaker": {"label": "1"}},
        {"start": 4000, "end": 4500, "text": "  ", "speaker": {"label": "3"}},
        {"start": 5000, "end": 6000, "text": "세 번째", "speaker": {"label": "1"}},
    ],
}


def _write_wav(path: Path, seconds: float) -> None:
    """무음 16kHz 모노 WAV를 쓴다(ffmpeg 없이 만든다)."""
    with wave.open(str(path), "wb") as writer:
        writer.setnchannels(1)
        writer.setsampwidth(2)
        writer.setframerate(16_000)
        writer.writeframes(b"\x00\x00" * int(16_000 * seconds))


async def _fake_convert(src: Path, dst: Path, *, max_seconds: int, **_: Any) -> None:
    """FFmpeg 대역. 변환 대신 1초 WAV를 쓰고 길이 상한만 같은 방식으로 검사한다."""
    _write_wav(dst, 1)
    if audio.wav_duration_seconds(dst) > max_seconds:
        raise audio.MediaError(413, "FILE_TOO_LARGE")


class _Server:
    """녹음 서버와 CLOVA를 함께 흉내 내는 MockTransport 핸들러."""

    def __init__(
        self, *, audio_status: int = 200, audio_body: bytes = b"AUDIO", clova: Any = None
    ) -> None:
        self.audio_status = audio_status
        self.audio_body = audio_body
        self.clova = _CLOVA_OK if clova is None else clova
        self.requests: list[httpx.Request] = []

    def __call__(self, request: httpx.Request) -> httpx.Response:
        self.requests.append(request)
        if request.url.host == "clova.example.test":
            if isinstance(self.clova, Exception):
                raise self.clova
            return httpx.Response(200, json=self.clova)
        return httpx.Response(self.audio_status, content=self.audio_body)

    def http(self) -> httpx.AsyncClient:
        return httpx.AsyncClient(transport=httpx.MockTransport(self))

    def stt(self, http: httpx.AsyncClient) -> ClovaSpeechClient:
        return ClovaSpeechClient(
            http=http, invoke_url="https://clova.example.test", secret="clova-secret"
        )


async def _run(server: _Server, tmp_path: Path, **kwargs: Any) -> Any:
    http = server.http()
    try:
        return await run_meeting_transcription(
            http=http,
            stt=server.stt(http),
            url=_AUDIO_URL,
            limits=kwargs.pop("limits", _LIMITS),
            work_root=str(tmp_path),
            convert=kwargs.pop("convert", _fake_convert),
        )
    finally:
        await http.aclose()


# ---------------------------------------------------------------- 흐름과 결과 모양

async def test_발언과_화자_엔진_버전을_돌려준다(tmp_path: Path) -> None:
    """발언은 시작 시각 순서, 빈 구간은 제외, 화자는 등장 순서의 중복 없는 목록이다."""
    result = await _run(_Server(), tmp_path)

    assert result.model_dump(by_alias=True) == {
        "engineVersion": "clova-speech-long.v1",
        "speakers": [{"key": "1"}, {"key": "2"}],
        "utterances": [
            {"speakerKey": "1", "startMs": 0, "endMs": 2500, "text": "첫 발언"},
            {"speakerKey": "2", "startMs": 3000, "endMs": 4000, "text": "두 번째 발언"},
            {"speakerKey": "1", "startMs": 5000, "endMs": 6000, "text": "세 번째"},
        ],
    }


async def test_CLOVA에_키와_화자_구분_옵션을_보낸다(tmp_path: Path) -> None:
    server = _Server()

    await _run(server, tmp_path)

    clova = next(r for r in server.requests if r.url.host == "clova.example.test")
    assert clova.headers["X-CLOVASPEECH-API-KEY"] == "clova-secret"
    body = clova.content
    assert b'"enable": true' in body
    assert b'"completion": "sync"' in body


async def test_발언이_없으면_NoSpeechError(tmp_path: Path) -> None:
    server = _Server(clova={"result": "COMPLETED", "segments": []})

    with pytest.raises(NoSpeechError):
        await _run(server, tmp_path)


@pytest.mark.parametrize(
    "clova",
    [
        {"result": "FAILED", "segments": []},
        {"result": "COMPLETED"},
        {"result": "COMPLETED", "segments": [{"text": "x"}]},
        httpx.ConnectError("boom"),
    ],
)
async def test_CLOVA_실패나_형식_불일치는_SttFailedError(tmp_path: Path, clova: Any) -> None:
    with pytest.raises(SttFailedError):
        await _run(_Server(clova=clova), tmp_path)


# ---------------------------------------------------------------- 내려받기와 상한

async def test_내려받기가_2xx가_아니면_503(tmp_path: Path) -> None:
    with pytest.raises(audio.MediaError) as error:
        await _run(_Server(audio_status=403), tmp_path)

    assert (error.value.status, error.value.code) == (503, "DEPENDENCY_UNAVAILABLE")


async def test_원본이_용량_상한을_넘으면_413(tmp_path: Path) -> None:
    limits = TranscribeLimits(max_download_bytes=3, max_audio_seconds=60)

    with pytest.raises(audio.MediaError) as error:
        await _run(_Server(audio_body=b"AUDIO"), tmp_path, limits=limits)

    assert (error.value.status, error.value.code) == (413, "FILE_TOO_LARGE")


async def test_변환_결과가_길이_상한을_넘으면_413(tmp_path: Path) -> None:
    """합성 WAV(1초)가 상한(0초)보다 길면 거절한다."""
    limits = TranscribeLimits(max_download_bytes=1024, max_audio_seconds=0)

    with pytest.raises(audio.MediaError) as error:
        await _run(_Server(), tmp_path, limits=limits)

    assert (error.value.status, error.value.code) == (413, "FILE_TOO_LARGE")


# ---------------------------------------------------------------- 임시 파일 정리

async def test_성공_뒤_임시_파일이_없다(tmp_path: Path) -> None:
    await _run(_Server(), tmp_path)

    assert list(tmp_path.iterdir()) == []


async def test_실패_뒤_임시_파일이_없다(tmp_path: Path) -> None:
    with pytest.raises(SttFailedError):
        await _run(_Server(clova={"result": "FAILED"}), tmp_path)

    assert list(tmp_path.iterdir()) == []


async def test_취소_뒤_임시_파일이_없다(tmp_path: Path) -> None:
    """전사 도중 요청이 취소돼도(CancelledError) 임시 폴더가 지워진다."""
    entered = asyncio.Event()

    async def slow_convert(src: Path, dst: Path, **_: Any) -> None:
        _write_wav(dst, 1)
        entered.set()
        await asyncio.sleep(60)

    task = asyncio.create_task(_run(_Server(), tmp_path, convert=slow_convert))
    await asyncio.wait_for(entered.wait(), 5)
    assert any(tmp_path.iterdir())  # 작업 중에는 임시 폴더가 있다

    task.cancel()
    with pytest.raises(asyncio.CancelledError):
        await task

    assert list(tmp_path.iterdir()) == []


# ---------------------------------------------------------------- FFmpeg 실제 변환

_FFMPEG = shutil.which("ffmpeg")


@pytest.mark.skipif(_FFMPEG is None, reason="ffmpeg가 설치돼 있지 않아 실제 변환 테스트를 건너뜀")
async def test_실제_FFmpeg로_합성_음성을_변환한다(tmp_path: Path) -> None:
    src = tmp_path / "in.wav"
    dst = tmp_path / "out.wav"
    _write_wav(src, 2)

    await audio.convert_to_wav(
        src, dst, ffmpeg_path=_FFMPEG, max_seconds=10, timeout_seconds=30
    )

    assert 1.9 < audio.wav_duration_seconds(dst) < 2.1


@pytest.mark.skipif(_FFMPEG is None, reason="ffmpeg가 설치돼 있지 않아 실제 변환 테스트를 건너뜀")
async def test_실제_FFmpeg는_길이_상한을_넘으면_거절한다(tmp_path: Path) -> None:
    src = tmp_path / "in.wav"
    _write_wav(src, 5)

    with pytest.raises(audio.MediaError) as error:
        await audio.convert_to_wav(
            src, tmp_path / "out.wav", ffmpeg_path=_FFMPEG, max_seconds=2, timeout_seconds=30
        )

    assert error.value.code == "FILE_TOO_LARGE"


@pytest.mark.skipif(_FFMPEG is None, reason="ffmpeg가 설치돼 있지 않아 실제 변환 테스트를 건너뜀")
async def test_실제_FFmpeg는_오디오가_아니면_415(tmp_path: Path) -> None:
    src = tmp_path / "in.bin"
    src.write_bytes(b"this is not audio")

    with pytest.raises(audio.MediaError) as error:
        await audio.convert_to_wav(
            src, tmp_path / "out.wav", ffmpeg_path=_FFMPEG, max_seconds=10, timeout_seconds=30
        )

    assert (error.value.status, error.value.code) == (415, "UNSUPPORTED_FILE_TYPE")


async def test_FFmpeg가_없으면_503(tmp_path: Path) -> None:
    """실행 파일을 못 찾는 경우. ffmpeg 설치 여부와 상관없이 항상 돈다."""
    src = tmp_path / "in.bin"
    src.write_bytes(b"x")

    with pytest.raises(audio.MediaError) as error:
        await audio.convert_to_wav(
            src,
            tmp_path / "out.wav",
            ffmpeg_path=str(tmp_path / "no-such-ffmpeg"),
            max_seconds=10,
            timeout_seconds=30,
        )

    assert (error.value.status, error.value.code) == (503, "DEPENDENCY_UNAVAILABLE")


# ---------------------------------------------------------------- API

@pytest.fixture
def overrides() -> Iterator[dict[Any, Any]]:
    from app.main import app

    yield app.dependency_overrides
    app.dependency_overrides.clear()


def _client(
    overrides: dict[Any, Any], server: _Server, monkeypatch: pytest.MonkeyPatch
) -> TestClient:
    from app.config import Settings
    from app.deps import get_http_client, get_settings, get_stt_client, get_transcribe_limits
    from app.main import app

    monkeypatch.setattr(audio, "convert_to_wav", _fake_convert)
    http = server.http()
    settings = Settings(spring_service_token=_TOKEN)
    overrides[get_settings] = lambda: settings
    overrides[get_http_client] = lambda: http
    overrides[get_stt_client] = lambda: server.stt(http)
    overrides[get_transcribe_limits] = lambda: _LIMITS
    return TestClient(app)


def test_API는_전사_결과를_camelCase로_돌려준다(
    overrides: dict[Any, Any], monkeypatch: pytest.MonkeyPatch
) -> None:
    response = _client(overrides, _Server(), monkeypatch).post(
        _PATH, json={"url": _AUDIO_URL}, headers=_AUTH
    )

    assert response.status_code == 200
    body = response.json()
    assert body["engineVersion"] == "clova-speech-long.v1"
    assert body["speakers"] == [{"key": "1"}, {"key": "2"}]
    assert body["utterances"][0] == {
        "speakerKey": "1", "startMs": 0, "endMs": 2500, "text": "첫 발언"
    }


@pytest.mark.parametrize(
    ("server", "status", "code"),
    [
        (_Server(audio_status=500), 503, "DEPENDENCY_UNAVAILABLE"),
        (_Server(audio_body=b"A" * (2 * 1024 * 1024)), 413, "FILE_TOO_LARGE"),
        (_Server(clova={"result": "COMPLETED", "segments": []}), 422, "NO_VALID_CONTENT"),
        (_Server(clova={"result": "FAILED"}), 503, "DEPENDENCY_UNAVAILABLE"),
    ],
)
def test_API_오류_매핑(
    overrides: dict[Any, Any],
    monkeypatch: pytest.MonkeyPatch,
    server: _Server,
    status: int,
    code: str,
) -> None:
    response = _client(overrides, server, monkeypatch).post(
        _PATH, json={"url": _AUDIO_URL}, headers=_AUTH
    )

    assert response.status_code == status
    assert response.json()["code"] == code
    assert "secret-signature" not in response.text


def test_API_토큰이_없으면_401(
    overrides: dict[Any, Any], monkeypatch: pytest.MonkeyPatch
) -> None:
    response = _client(overrides, _Server(), monkeypatch).post(_PATH, json={"url": _AUDIO_URL})

    assert response.status_code == 401


@pytest.mark.parametrize("url", ["", "ftp://x/y", "not a url"])
def test_API_URL_형식이_틀리면_400(
    overrides: dict[Any, Any], monkeypatch: pytest.MonkeyPatch, url: str
) -> None:
    response = _client(overrides, _Server(), monkeypatch).post(
        _PATH, json={"url": url}, headers=_AUTH
    )

    assert response.status_code == 400


def test_CLOVA_설정이_없으면_503(overrides: dict[Any, Any]) -> None:
    from app.config import Settings
    from app.deps import get_http_client, get_settings
    from app.main import app

    settings = Settings(spring_service_token=_TOKEN)
    overrides[get_settings] = lambda: settings
    overrides[get_http_client] = lambda: httpx.AsyncClient()

    response = TestClient(app).post(_PATH, json={"url": _AUDIO_URL}, headers=_AUTH)

    assert response.status_code == 503


def test_로그에_URL_서명과_전사문과_키가_없다(
    overrides: dict[Any, Any],
    monkeypatch: pytest.MonkeyPatch,
    caplog: pytest.LogCaptureFixture,
) -> None:
    caplog.set_level(logging.DEBUG)
    client = _client(overrides, _Server(), monkeypatch)

    client.post(_PATH, json={"url": _AUDIO_URL}, headers=_AUTH)
    client.post(_PATH, json={"url": _AUDIO_URL}, headers={"Authorization": "Bearer wrong"})

    for secret in ("secret-signature", "첫 발언", "두 번째 발언", "clova-secret", _TOKEN):
        assert secret not in caplog.text
    assert "transcribe_done" in caplog.text


# ---------------------------------------------------------------- 수정 라운드 1: 동시 처리 제한

async def test_전사_동시_처리는_세마포어로_제한한다(tmp_path: Path) -> None:
    running = 0
    peak = 0

    async def tracking_convert(src: Path, dst: Path, **kwargs: Any) -> None:
        nonlocal running, peak
        running += 1
        peak = max(peak, running)
        await asyncio.sleep(0.05)
        running -= 1
        await _fake_convert(src, dst, **kwargs)

    gate = asyncio.Semaphore(2)
    server = _Server()
    http = server.http()

    async def one() -> Any:
        return await run_meeting_transcription(
            http=http, stt=server.stt(http), url=_AUDIO_URL, limits=_LIMITS,
            work_root=str(tmp_path), convert=tracking_convert, gate=gate,
        )

    await asyncio.gather(*(one() for _ in range(5)))
    await http.aclose()

    assert peak == 2
