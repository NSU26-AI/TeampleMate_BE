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


class TimetableParseResponse(TimetableParseResult):
    model_id: str = Field(alias="modelId")
    prompt_version: str = Field(alias="promptVersion")
