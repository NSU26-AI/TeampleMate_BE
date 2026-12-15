import base64
import binascii
import re
import warnings
from io import BytesIO
from typing import Annotated, Literal

from PIL import Image, UnidentifiedImageError
from pydantic import AfterValidator, BaseModel, ConfigDict, Field, model_validator

MAX_IMAGE_BYTES = 10 * 1024 * 1024
MAX_BASE64_LENGTH = 4 * ((MAX_IMAGE_BYTES + 2) // 3)


class TimetableParseRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", serialize_by_alias=True)

    mime_type: Literal["image/png", "image/jpeg"] = Field(alias="mimeType")
    image_base64: str = Field(
        alias="imageBase64", min_length=1, max_length=MAX_BASE64_LENGTH, repr=False
    )

    @model_validator(mode="after")
    def validate_image(self) -> "TimetableParseRequest":
        content = self.image_bytes()
        if not content or len(content) > MAX_IMAGE_BYTES:
            raise ValueError("이미지는 1바이트 이상 10 MiB 이하여야 합니다")
        try:
            with warnings.catch_warnings():
                warnings.simplefilter("error", Image.DecompressionBombWarning)
                with Image.open(BytesIO(content)) as image:
                    expected = "PNG" if self.mime_type == "image/png" else "JPEG"
                    if image.format != expected or getattr(image, "n_frames", 1) != 1:
                        raise ValueError("이미지 형식을 확인해 주세요")
                    image.verify()
        except (
            UnidentifiedImageError,
            OSError,
            SyntaxError,
            Image.DecompressionBombError,
            Image.DecompressionBombWarning,
        ):
            raise ValueError("이미지를 읽을 수 없습니다") from None
        return self

    def image_bytes(self) -> bytes:
        try:
            return base64.b64decode(self.image_base64, validate=True)
        except (binascii.Error, ValueError):
            raise ValueError("올바른 base64 이미지가 필요합니다") from None


def _text(value: str) -> str:
    if not value.strip():
        raise ValueError("수업 문구는 비어 있을 수 없습니다")
    return value.strip()


def _clock(value: str) -> str:
    if not re.fullmatch(r"(?:[01][0-9]|2[0-3]):[0-5][0-9]", value):
        raise ValueError("시각은 HH:mm 형식이어야 합니다")
    return value


class TimetableClass(BaseModel):
    """이미지에서 확인한 주간 수업 하나. 월요일은 1, 일요일은 7이다."""

    model_config = ConfigDict(extra="forbid", serialize_by_alias=True)

    title: Annotated[str, AfterValidator(_text)]
    day_of_week: int = Field(alias="dayOfWeek", ge=1, le=7, strict=True)
    start_time: Annotated[str, AfterValidator(_clock)] = Field(alias="startTime")
    end_time: Annotated[str, AfterValidator(_clock)] = Field(alias="endTime")
    location: Annotated[str, AfterValidator(_text)] | None

    @model_validator(mode="after")
    def validate_range(self) -> "TimetableClass":
        if self.start_time >= self.end_time:
            raise ValueError("종료 시각은 시작 시각 이후여야 합니다")
        return self


class TimetableParseResult(BaseModel):
    """이미지에서 읽은 수업 목록. 읽을 수 있는 수업이 없으면 빈 목록이다."""

    model_config = ConfigDict(extra="forbid", serialize_by_alias=True)

    events: list[TimetableClass]

    @model_validator(mode="after")
    def normalize_events(self) -> "TimetableParseResult":
        events = sorted(
            self.events, key=lambda e: (e.day_of_week, e.start_time, e.end_time)
        )
        normalized: list[TimetableClass] = []
        for event in events:
            if normalized and event == normalized[-1]:
                continue
            if (
                normalized
                and event.day_of_week == normalized[-1].day_of_week
                and event.start_time < normalized[-1].end_time
            ):
                raise ValueError("같은 요일의 수업 시간이 겹칩니다")
            normalized.append(event)
        self.events = normalized
        return self


# ───────────────────────── v2 읽기 전용 중간 스키마 ─────────────────────────
# 개발자용 설명은 # 주석으로 쓴다. 클래스 docstring과 Field(description)는 LLM에 보내는 스키마에 실리기 때문이다.
#
# 왜 중간 스키마가 있나: v1은 모델이 "HH:mm"을 바로 적게 했고, 블록 아랫변이 눈금 안쪽(예: 12시 칸의 5/6 지점)에
# 있는데도 정시로 반올림하거나 눈금을 한 칸 잘못 짚었다. v2는 모델에게 "읽기"만 시킨다.
# 즉 블록 윗변이 어느 눈금 선 아래 어디쯤인지(눈금 시각 + 칸 안 비율)와 블록 높이(눈금 칸 수)를 적게 하고,
# 분으로 바꾸는 계산은 이 파일의 코드가 한다(ai.md 1절: 숫자 계산은 코드, LLM은 읽기).
# Spring에 나가는 응답(TimetableParseResponse)은 그대로이고, 이 클래스들은 AI 서버 안에서만 쓴다.

# 비율을 분으로 바꾼 뒤 맞추는 단위(분). 시간표 경계는 5분 단위가 대부분이라 읽기 오차를 흡수한다
_MINUTE_STEP = 5


def _edge_to_clock(hour: int, fraction: float) -> str:
    """눈금 선의 시(24시간제)와 그 선에서 칸 높이 대비 떨어진 비율로 'HH:mm'을 계산한다.

    예: hour=12, fraction=0.83 -> 12:50 (눈금 한 칸이 1시간이므로 비율 x 60분, 5분 단위로 반올림)
    비율이 1에 가까워 60분이 되면 다음 시의 정시로 올린다(예: 11 + 0.99 -> 12:00).
    """
    minutes = hour * 60 + round(fraction * 60 / _MINUTE_STEP) * _MINUTE_STEP
    if minutes >= 24 * 60:
        raise ValueError("시각이 하루를 넘습니다")
    return f"{minutes // 60:02d}:{minutes % 60:02d}"


class TimetableReadingClass(BaseModel):
    """이미지에서 읽은 수업 하나. 시각은 HH:mm이 아니라 눈금 위치와 블록 높이로 적는다."""

    model_config = ConfigDict(extra="forbid", serialize_by_alias=True)

    title: Annotated[str, AfterValidator(_text)]
    day_of_week: int = Field(alias="dayOfWeek", ge=1, le=7, strict=True)
    location: Annotated[str, AfterValidator(_text)] | None
    start_hour: int = Field(
        alias="startHour", ge=0, le=23, strict=True,
        description="블록 윗변과 같은 높이이거나 바로 위에 있는 가로 눈금 선의 시각(24시간제 정수)",
    )
    start_fraction: float = Field(
        alias="startFraction", ge=0, lt=1,
        description="그 눈금 선에서 블록 윗변까지의 거리를 눈금 한 칸의 높이로 나눈 값(0이면 선과 같은 높이)",
    )
    # 필드 순서가 곧 모델이 적는 순서다. 윗변 위치를 먼저 적고, 높이는 그 뒤에 적게 한다
    height_in_cells: float = Field(
        alias="heightInCells", gt=0, le=24,
        description="블록 윗변에서 아랫변까지의 높이를 눈금 한 칸(1시간)의 높이로 나눈 값. 예: 50분 수업 0.83",
    )

    def to_class(self) -> TimetableClass:
        """눈금 위치와 높이를 분으로 계산해 Spring 계약의 수업(TimetableClass)으로 바꾼다. 형식 위반은 ValueError."""
        start = _edge_to_clock(self.start_hour, self.start_fraction)
        start_minutes = int(start[:2]) * 60 + int(start[3:])
        # 종료 = 시작 + 높이 x 60분. 시작과 같은 5분 단위로 맞춘다
        end_minutes = start_minutes + round(self.height_in_cells * 60 / _MINUTE_STEP) * _MINUTE_STEP
        if end_minutes >= 24 * 60:
            raise ValueError("시각이 하루를 넘습니다")
        return TimetableClass(
            title=self.title,
            dayOfWeek=self.day_of_week,
            startTime=start,
            endTime=f"{end_minutes // 60:02d}:{end_minutes % 60:02d}",
            location=self.location,
        )


class TimetableReadingResult(BaseModel):
    """이미지에서 읽은 수업 목록. 읽을 수 있는 수업이 없으면 빈 목록이다."""

    model_config = ConfigDict(extra="forbid", serialize_by_alias=True)

    events: list[TimetableReadingClass]

    @model_validator(mode="after")
    def validate_convertible(self) -> "TimetableReadingResult":
        # 변환이 안 되는 답(종료가 시작보다 앞, 같은 요일 겹침 등)은 여기서 ValueError가 되어
        # LLMClient가 형식 오류로 보고 1회 다시 부른다(ai.md 2절). 결과는 버리고 통과 여부만 본다
        self.to_result()
        return self

    def to_result(self) -> TimetableParseResult:
        """Spring 계약 모양(TimetableParseResult)으로 계산해 돌려준다."""
        return TimetableParseResult(events=[e.to_class() for e in self.events])


class TimetableParseResponse(TimetableParseResult):
    model_id: str = Field(alias="modelId")
    prompt_version: str = Field(alias="promptVersion")
