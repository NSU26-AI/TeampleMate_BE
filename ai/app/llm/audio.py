"""녹음 파일 내려받기와 FFmpeg 변환 (이슈 #81).

    presigned URL --download--> 임시 폴더/source.bin --convert--> 임시 폴더/audio.wav

변환 결과는 16kHz 모노 16bit WAV다. 이 형식은 길이를 파일 크기만으로 정확히 알 수 있어
(ffprobe 없이) 길이 상한을 검사하기 쉽다.

여기 함수는 임시 폴더를 만들지도 지우지도 않는다. 폴더 수명은 부르는 쪽
(nodes/meeting_transcribe.py)이 `with TemporaryDirectory`로 정해, 성공·실패·취소 어느 쪽이든
지워지게 한다. 원본 파일명은 URL에서 가져오지 않는다(경로 조작 방지, 고정 이름만 쓴다).

오류에는 URL(서명 포함)이나 파일 내용을 넣지 않는다(ai.md 6절).
FFmpeg는 별도 프로세스를 asyncio로 실행하므로 요청 이벤트 루프를 막지 않는다(ai.md 10절).
"""

import asyncio
import wave
from pathlib import Path

import httpx

# 내려받은 바이트를 파일에 쓰는 단위(바이트)
_CHUNK_SIZE = 1024 * 1024
# 16kHz 모노 16bit PCM의 초당 바이트 수. 길이 계산에 쓰지 않고 상한 환산에만 참고한다
WAV_SAMPLE_RATE = 16_000


class MediaError(Exception):
    """호출자에게 알릴 수 있는 녹음 처리 오류. 메시지에는 URL·파일 내용을 넣지 않는다."""

    def __init__(self, status: int, code: str) -> None:
        """
        Args:
            status: 응답으로 돌려줄 HTTP 상태 코드
            code: API 명세 1절의 오류 코드 (FILE_TOO_LARGE, UNSUPPORTED_FILE_TYPE, DEPENDENCY_UNAVAILABLE)
        """
        super().__init__(code)
        self.status = status
        self.code = code


async def download(
    http: httpx.AsyncClient, url: str, dest: Path, *, max_bytes: int
) -> None:
    """URL의 파일을 dest에 내려받는다. 상한을 넘으면 중단한다.

    Raises:
        MediaError: 413 FILE_TOO_LARGE(상한 초과), 503 DEPENDENCY_UNAVAILABLE(접속 실패, 2xx 아님)
    """
    try:
        # stream: 본문을 한꺼번에 메모리에 올리지 않고 조각으로 받는다
        async with http.stream("GET", url) as response:
            if not response.is_success:
                raise MediaError(503, "DEPENDENCY_UNAVAILABLE")
            declared = response.headers.get("content-length")
            if declared is not None and declared.isdigit() and int(declared) > max_bytes:
                raise MediaError(413, "FILE_TOO_LARGE")
            received = 0
            with dest.open("wb") as out:
                async for chunk in response.aiter_bytes(_CHUNK_SIZE):
                    received += len(chunk)
                    if received > max_bytes:
                        raise MediaError(413, "FILE_TOO_LARGE")
                    out.write(chunk)
    except httpx.HTTPError:
        # httpx 예외 메시지에 URL이 들어 있을 수 있어 버리고 새 오류로 바꾼다
        raise MediaError(503, "DEPENDENCY_UNAVAILABLE") from None


def wav_duration_seconds(path: Path) -> float:
    """WAV 파일의 길이(초). WAV로 읽지 못하면 wave.Error가 난다."""
    with wave.open(str(path), "rb") as reader:
        return reader.getnframes() / reader.getframerate()


async def convert_to_wav(
    src: Path,
    dst: Path,
    *,
    ffmpeg_path: str,
    max_seconds: int,
    timeout_seconds: float,
) -> None:
    """FFmpeg로 src를 16kHz 모노 WAV(dst)로 바꾸고 길이 상한을 검사한다.

    `-t max_seconds+1`로 변환 길이를 잘라 두므로, 끝없이 긴 입력이 와도 임시 파일이 상한
    근처 크기를 넘지 않는다. 잘린 결과가 상한보다 길면 거절한다.

    Raises:
        MediaError: 415 UNSUPPORTED_FILE_TYPE(오디오로 변환 불가), 413 FILE_TOO_LARGE(길이 초과),
            503 DEPENDENCY_UNAVAILABLE(FFmpeg 없음·시간 초과)
    """
    try:
        process = await asyncio.create_subprocess_exec(
            ffmpeg_path, "-nostdin", "-v", "error", "-y",
            "-i", str(src),
            "-vn", "-t", str(max_seconds + 1),
            "-ac", "1", "-ar", str(WAV_SAMPLE_RATE), "-c:a", "pcm_s16le",
            str(dst),
            stdin=asyncio.subprocess.DEVNULL,
            # FFmpeg의 오류 출력에는 경로 같은 값이 들어 있어 읽지 않고 버린다
            stdout=asyncio.subprocess.DEVNULL,
            stderr=asyncio.subprocess.DEVNULL,
        )
    except FileNotFoundError:
        raise MediaError(503, "DEPENDENCY_UNAVAILABLE") from None

    try:
        return_code = await asyncio.wait_for(process.wait(), timeout_seconds)
    except BaseException as error:
        # 시간 초과뿐 아니라 요청 취소(CancelledError)에도 FFmpeg를 남기지 않는다
        if process.returncode is None:
            process.kill()
            await process.wait()
        if isinstance(error, asyncio.TimeoutError):
            raise MediaError(503, "DEPENDENCY_UNAVAILABLE") from None
        raise

    if return_code != 0 or not dst.exists():
        raise MediaError(415, "UNSUPPORTED_FILE_TYPE")
    try:
        duration = wav_duration_seconds(dst)
    except (wave.Error, EOFError):
        raise MediaError(415, "UNSUPPORTED_FILE_TYPE") from None
    if duration > max_seconds:
        raise MediaError(413, "FILE_TOO_LARGE")
