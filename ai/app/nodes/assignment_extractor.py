from google.genai import types

from app.llm.client import LLMClient
from app.prompts import Prompt
from app.schemas.planning import AssignmentDraft, AssignmentExtractRequest


async def run_assignment_extraction(
    llm: LLMClient, request: AssignmentExtractRequest, *, prompt: Prompt
) -> AssignmentDraft:
    parts: list[types.Part] = []
    if request.source_text:
        parts.append(types.Part.from_text(text="과제 안내문 텍스트"))
        parts.append(types.Part.from_text(text=request.source_text))
    for file in request.files:
        label = "과제 안내문 파일" if file.role == "ASSIGNMENT" else "선택 평가표 파일"
        parts.append(types.Part.from_text(text=label))
        parts.append(
            types.Part.from_bytes(data=file.content(), mime_type=file.mime_type)
        )
    return await llm.generate(
        instructions=prompt.text,
        input=parts,  # type: ignore[arg-type]
        output_type=AssignmentDraft,
    )
