"""녹음 URL을 받아 발언 목록으로 바꾸는 실행 (이슈 #81).

    URL → 내려받기 → FFmpeg 변환(길이 상한) → CLOVA 전사 → TranscribeResponse

임시 파일은 요청마다 만든 임시 폴더 하나에만 둔다. `with TemporaryDirectory`가 성공, 실패,
요청 취소(CancelledError) 어느 경우에도 폴더째 지운다. 로그와 예외에는 URL·전사문을 넣지 않는다.
부르는 곳은 app/main.py의 전사 API(Spring이 호출)다.
"""

import asyncio
import contextlib
import tempfile
from collections.abc import Awaitable, Callable
from dataclasses import dataclass
from pathlib import Path

import httpx

from app.llm import audio
from app.llm.stt import ENGINE_VERSION, ClovaSpeechClient
from app.schemas.meeting import Speaker, TranscribeResponse, Utterance


class NoSpeechError(Exception):
    """전사 결과에 발언이 하나도 없다(무음이거나 인식 실패). 422 NO_VALID_CONTENT로 알린다."""


@dataclass(frozen=True)
class TranscribeLimits:
    """녹음 처리 한도."""

    max_download_bytes: int
    max_audio_seconds: int
    ffmpeg_path: str = "ffmpeg"
    ffmpeg_timeout_seconds: float = 600.0


# 변환 함수의 모양. 테스트가 FFmpeg 없이 흐름을 확인할 수 있게 바꿔 끼운다
Converter = Callable[..., Awaitable[None]]


async def run_meeting_transcription(
    *,
    http: httpx.AsyncClient,
    stt: ClovaSpeechClient,
    url: str,
    limits: TranscribeLimits,
    work_root: str | None = None,
    convert: Converter | None = None,
    gate: asyncio.Semaphore | None = None,
) -> TranscribeResponse:
    """녹음을 내려받아 변환하고 전사한다.

    Args:
        http: 내려받기에 쓰는 HTTP 연결
        stt: CLOVA Speech 클라이언트
        url: Spring이 준 짧은 TTL의 presigned GET 주소
        limits: 용량·길이 상한과 FFmpeg 설정
        work_root: 임시 폴더를 만들 위치. None이면 시스템 임시 폴더(테스트가 바꾼다)
        gate: 동시에 처리할 전사 수를 제한하는 세마포어. None이면 제한 없음
        convert: 변환 함수. None이면 FFmpeg(audio.convert_to_wav)를 부를 때 찾아 쓴다

    Raises:
        audio.MediaError: 내려받기·변환 실패, 용량·길이 초과
        SttFailedError: 전사 호출 실패
        NoSpeechError: 발언이 없음
    """
    # 내려받기·FFmpeg·STT가 모두 무거워 동시에 몇 개만 돌린다. 자리가 날 때까지 기다린다
    async with gate if gate is not None else contextlib.nullcontext():
        return await _transcribe(http, stt, url, limits, work_root, convert)


async def _transcribe(
    http: httpx.AsyncClient,
    stt: ClovaSpeechClient,
    url: str,
    limits: TranscribeLimits,
    work_root: str | None,
    convert: Converter | None,
) -> TranscribeResponse:
    """run_meeting_transcription의 본체(동시 처리 제한 안쪽)."""
    with tempfile.TemporaryDirectory(prefix="meeting-", dir=work_root) as directory:
        workdir = Path(directory)
        source = workdir / "source.bin"
        wav = workdir / "audio.wav"

        await audio.download(http, url, source, max_bytes=limits.max_download_bytes)
        await (convert or audio.convert_to_wav)(
            source,
            wav,
            ffmpeg_path=limits.ffmpeg_path,
            max_seconds=limits.max_audio_seconds,
            timeout_seconds=limits.ffmpeg_timeout_seconds,
        )
        utterances = await stt.transcribe(wav)

    if not utterances:
        raise NoSpeechError
    return TranscribeResponse(
        engineVersion=ENGINE_VERSION,
        speakers=_speakers(utterances),
        utterances=utterances,
    )


def _speakers(utterances: list[Utterance]) -> list[Speaker]:
    """등장 순서대로 중복 없는 화자 목록을 만든다."""
    keys = dict.fromkeys(u.speaker_key for u in utterances)
    return [Speaker(key=key) for key in keys]
