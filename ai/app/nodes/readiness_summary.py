import json

from app.llm.client import ExtractionFailedError, LLMClient
from app.prompts import Prompt
from app.schemas.planning import (
    ReadinessRequest,
    ReadinessResult,
    ReadinessStatus,
    ReadinessSummary,
)


def readiness_items(request: ReadinessRequest) -> list[ReadinessStatus]:
    result = []
    for item in request.items:
        status = (
            "EMPTY"
            if item.total_task_count == 0
            else "READY"
            if item.completed_task_count == item.total_task_count
            else "INSUFFICIENT"
        )
        result.append(ReadinessStatus(**item.model_dump(), status=status))
    return result


async def summarize_readiness(
    llm: LLMClient, request: ReadinessRequest, *, prompt: Prompt
) -> ReadinessResult:
    items = readiness_items(request)
    facts = [
        {
            "id": i.rubric_item_id,
            "title": i.title,
            "status": i.status,
            "completed": i.completed_task_count,
            "total": i.total_task_count,
        }
        for i in items
    ]
    selection = await llm.generate(
        instructions=prompt.text,
        input=json.dumps(facts, ensure_ascii=False),
        output_type=ReadinessSummary,
    )
    missing = {i.rubric_item_id: i for i in items if i.status != "READY"}
    ids = selection.focus_rubric_item_ids
    if len(ids) != len(set(ids)) or set(ids) != set(missing):
        raise ExtractionFailedError()
    lines = []
    for item_id in ids:
        item = missing[item_id]
        if item.status == "EMPTY":
            lines.append(f"{item.title}에 연결된 업무가 없습니다.")
        else:
            lines.append(
                f"{item.title}의 업무 {item.total_task_count}개 중 "
                f"{item.completed_task_count}개를 완료했습니다."
            )
    ready = [i.title for i in items if i.status == "READY"]
    if ready:
        lines.append("연결 업무를 모두 완료한 항목: " + ", ".join(ready) + ".")
    return ReadinessResult(
        items=items, summary=" ".join(lines)[:4000].strip() or "확인할 항목이 없습니다."
    )
