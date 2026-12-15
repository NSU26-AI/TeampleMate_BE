"""CLOVA Speech 장문 인식 클라이언트 (이슈 #81).

변환한 WAV를 CLOVA Speech에 올려 화자 구분과 시간 구간이 붙은 발언 목록을 받는다.

    ClovaSpeechClient.transcribe(wav) → [Utterance]  (speaker 라벨 → speakerKey)

요청·응답 형식은 CLOVA Speech 장문 인식의 "파일 업로드" 방식(POST {invokeUrl}/recognizer/upload,
헤더 X-CLOVASPEECH-API-KEY, multipart의 media + params)을 기준으로 썼다. 기술스택 문서가
"샘플·계정 통과 후 고정"으로 둔 부분이라, 실제 계정으로 응답을 확인하기 전까지는 추정이다.
확인할 곳: params의 diarization 이름, 응답의 segments[].speaker.label, start·end 단위(밀리초).

오류에는 응답 본문과 전사문, 키를 넣지 않는다(ai.md 6절).
"""

import json
from pathlib import Path
from typing import Any

import httpx

from app.schemas.meeting import Utterance

# STT 엔진 식별자. CLOVA가 응답에 엔진 버전을 주지 않아 우리가 정한 이름이다.
# 엔진 설정(언어, 화자 구분 옵션)이 바뀌면 올려서 어느 설정의 전사인지 구분한다
ENGINE_VERSION = "clova-speech-long.v1"

# 전사 호출 한 번의 시간 제한(초). 동기(sync) 방식이라 길이에 비례해 길어진다
_TRANSCRIBE_TIMEOUT_SECONDS = 600.0


class SttFailedError(Exception):
    """STT 호출이 실패했다(통신 오류, 오류 응답, 형식 불일치). 상세 내용은 담지 않는다."""


class ClovaSpeechClient:
    """CLOVA Speech 장문 인식 호출. 연결(httpx)과 설정은 밖에서 받는다(생성자 주입)."""

    def __init__(
        self, *, http: httpx.AsyncClient, invoke_url: str, secret: str
    ) -> None:
        """
        Args:
            http: 앱이 공유하는 HTTP 연결
            invoke_url: CLOVA 콘솔의 Invoke URL (끝의 /는 있어도 없어도 된다)
            secret: CLOVA 콘솔의 Secret Key. 로그에 남기지 않는다
        """
        self._http = http
        self._url = invoke_url.rstrip("/") + "/recognizer/upload"
        self._secret = secret

    async def transcribe(self, wav: Path) -> list[Utterance]:
        """WAV 파일을 전사한다. 발언은 시작 시각 순서다.

        Raises:
            SttFailedError: 통신 실패, 2xx가 아님, result가 COMPLETED가 아님, 응답 형식 불일치
        """
        params = {
            "language": "ko-KR",
            "completion": "sync",
            "diarization": {"enable": True},
            "wordAlignment": False,
            "fullText": False,
        }
        try:
            # 파일을 읽는 동안 이벤트 루프가 잠깐 막히지만 변환 결과(WAV)를 한 번 읽는 정도다
            with wav.open("rb") as media:
                response = await self._http.post(
                    self._url,
                    headers={"X-CLOVASPEECH-API-KEY": self._secret},
                    files={
                        "media": ("audio.wav", media, "audio/wav"),
                        "params": (None, json.dumps(params), "application/json"),
                    },
                    timeout=_TRANSCRIBE_TIMEOUT_SECONDS,
                )
            if not response.is_success:
                raise SttFailedError
            body = response.json()
        except (httpx.HTTPError, ValueError):
            # 예외 메시지에 URL이나 응답이 들어 있을 수 있어 버린다
            raise SttFailedError from None
        return _parse_segments(body)


def _parse_segments(body: Any) -> list[Utterance]:
    """CLOVA 응답을 발언 목록으로 바꾼다. 읽지 못하면 SttFailedError."""
    if not isinstance(body, dict) or body.get("result") != "COMPLETED":
        raise SttFailedError
    segments = body.get("segments")
    if not isinstance(segments, list):
        raise SttFailedError

    utterances: list[Utterance] = []
    for segment in segments:
        try:
            text = str(segment["text"]).strip()
            if not text:
                continue  # 빈 구간은 건너뛴다
            speaker = segment.get("speaker") or {}
            label = speaker.get("label") or speaker.get("name") or "unknown"
            utterances.append(
                Utterance(
                    speakerKey=str(label),
                    startMs=int(segment["start"]),
                    endMs=int(segment["end"]),
                    text=text,
                )
            )
        except (KeyError, TypeError, ValueError, AttributeError):
            raise SttFailedError from None
    utterances.sort(key=lambda u: (u.start_ms, u.end_ms))
    return utterances
