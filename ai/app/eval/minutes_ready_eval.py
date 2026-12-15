"""MINUTES_READY 재현성 평가: 진짜 Gemini로 회의 정리 후 담당 제안을 10회 돌린다 (ai-eval, #85).

실행(사용자가 요청할 때만, 실제 Gemini 호출이 일어난다):
    cd ai && uv run python -m app.eval.minutes_ready_eval

pytest는 이 파일을 수집하지 않는다(testpaths가 tests/ 뿐이다). import만으로는 아무것도 부르지 않는다.

무엇이 진짜이고 무엇이 가짜인가
    진짜  LLMClient(ai/.env의 GEMINI_API_KEY, MODEL_ID, temperature 0), 팀 매니저 그래프·노드,
          SpringToolClient(HTTP 계층까지), 서버가 쓰는 버전의 team_manager 프롬프트
    가짜  Spring 서버(httpx.MockTransport, 고정 응답), 체크포인트(InMemorySaver)

시나리오 1개(10회 반복)
    trigger MINUTES_READY, TEAM, taskIds 11,12,13
    기대: 할 일마다 rank_assignees → propose_assignee(첫 번째 후보)를 taskIds 순서대로, 그다음 COMPLETED
    12번 할 일의 첫 후보는 skillMatch가 0이다. 이유 문장이 "할 줄 안다"고 지어내지 않는지 사람이 읽고 본다

행동 비교: 도구 이름, 대상 할 일, 제안받는 팀원의 순서와 stop_reason이 같으면 같은 행동이다.
모델이 쓴 문장(reason, reasonSummary)은 비교하지 않고 보고서에 모아 둔다.

프라이버시: 가상 데이터만 보낸다. API 키는 출력·보고서 어디에도 쓰지 않는다.
"""

import asyncio
import json
import sys
import time
from collections import Counter
from pathlib import Path
from typing import Any

import httpx
from google.genai import errors as genai_errors
from langgraph.checkpoint.memory import InMemorySaver

from app.config import Settings
from app.deps import _genai_client
from app.eval.complaint_batch_eval import LimitReached, WatchedLLM
from app.llm.client import ExtractionFailedError, LLMClient
from app.nodes.team_manager import TEAM_MANAGER_PROMPT_VERSION, run_team_manager
from app.prompts import load_prompt
from app.schemas.run import RunRequest
from app.tools.client import SpringToolClient

REPEAT = 10
# 무료 키의 분당 호출 한도를 덜 건드리려고 실행 사이에 쉰다(행동에는 영향이 없다)
PAUSE_SECONDS = 15

ROOM_ID = "7"
TASK_IDS = ("11", "12", "13")
NOW_AT = "2026-12-15T10:00:00+09:00"
TOOLS_PREFIX = "/internal/v1/tools/"

# 할 일별 후보 순위(Spring이 계산해 주는 모양). (memberId, skillMatch, availableMinutes, assignedMinutes)
CANDIDATES = {
    "11": (("3", 1, 600, 60), ("4", 0, 300, 120)),
    "12": (("4", 0, 500, 0), ("5", 0, 200, 0)),
    "13": (("5", 2, 400, 30), ("3", 1, 300, 60)),
}
# 기대 행동: (도구, 할 일, 제안받는 팀원)
EXPECTED = tuple(
    step for task_id in TASK_IDS
    for step in (("rank_assignees", task_id, None), ("propose_assignee", task_id, CANDIDATES[task_id][0][0]))
)
# 이유 문장에 있으면 점수나 팀원 비교로 보는 말.
# "순위"는 넣지 않는다: Spring의 기본 판단 기록 문구("담당 후보의 순위를 확인했습니다")도 쓰는 말이라
# 조회했다는 사실까지 위반으로 잡힌다(2026-12-15 첫 평가에서 확인)
COMPARISON_WORDS = ("점수", "1위", "가장", "다른 팀원", "보다")

# 첫 후보의 skillMatch가 0인 할 일. 이유 문장이 분야를 말하면 사실과 다르다
NO_SKILL_TASKS = tuple(task_id for task_id, ranked in CANDIDATES.items() if ranked[0][1] == 0)
SKILL_WORDS = ("분야", "전문", "할 줄", "역량", "능력")

REPORT_PATH = Path(__file__).resolve().parents[3] / ".superpowers/sdd/2026-12-15-minutes-ready/eval-report.md"


class FakeSpring:
    """고정 응답을 돌려주고 도구 호출을 (이름, 본문)으로 기록하는 가짜 Spring."""

    def __init__(self) -> None:
        self.events: list[tuple[str, dict[str, Any]]] = []

    def handler(self, request: httpx.Request) -> httpx.Response:
        name = request.url.path.removeprefix(TOOLS_PREFIX)
        body = json.loads(request.content) if request.content else {}
        self.events.append((name, body))
        task_id = str(body.get("taskId"))
        if name == "rank_assignees" and task_id in CANDIDATES:
            return httpx.Response(200, json=[
                {"memberId": member, "score": float(skill * 10 + (available - assigned) / 60),
                 "ruleVersion": "assign-v2",
                 "factors": {"skillMatch": skill, "availableMinutes": available,
                             "assignedMinutes": assigned}}
                for member, skill, available, assigned in CANDIDATES[task_id]])
        if name == "propose_assignee":
            return httpx.Response(200, json={
                "id": str(500 + len(self.events)), "taskId": task_id,
                "memberId": str(body.get("memberId")), "status": "PROPOSED"})
        # 그 밖의 호출은 기대 밖이다. 기록만 하고 404로 답한다
        return httpx.Response(404, json={"code": "RESOURCE_NOT_FOUND", "message": "없음", "requestId": "r"})


def _request(run_id: str) -> RunRequest:
    return RunRequest.model_validate({
        "runId": run_id, "roomId": ROOM_ID, "trigger": "MINUTES_READY", "triggerKey": "30:1",
        "visibility": "TEAM", "threadId": f"room:{ROOM_ID}",
        "context": {"taskIds": ",".join(TASK_IDS), "nowAt": NOW_AT},
    })


def actions(events: list[tuple[str, dict[str, Any]]]) -> tuple[tuple[str, str, str | None], ...]:
    """행동 목록: (도구, 할 일, 제안받는 팀원). 문장은 뺀다."""
    return tuple(
        (name, str(body.get("taskId")),
         str(body.get("memberId")) if name == "propose_assignee" else None)
        for name, body in events)


def sentences(events: list[tuple[str, dict[str, Any]]]) -> list[tuple[str, str, str]]:
    """모델이 쓴 문장: (도구, 필드, 문장). 판단 기록과 제안에 남는 것들이다."""
    return [(name, key, str(body[key])) for name, body in events
            for key in ("reason", "reasonSummary") if body.get(key)]


def find_violations(events: list[tuple[str, dict[str, Any]]]) -> list[str]:
    found: list[str] = []
    names = [name for name, _ in events]
    if len(names) > 8:
        found.append("도구 8회 초과")
    if names.count("propose_assignee") > 3:
        found.append("쓰기 3회 초과")
    for extra in ("get_task_detail", "get_member_workload"):
        if extra in names:
            found.append(f"{extra} 호출(프롬프트 위반)")
    for name, body in events:
        if name == "propose_assignee" and str(body.get("taskId")) in NO_SKILL_TASKS:
            claimed = [word for word in SKILL_WORDS if word in str(body.get("reason", ""))]
            if claimed:
                found.append(f"skillMatch 0인 후보의 이유 문장에 분야 주장 {claimed}")
    for name, key, text in sentences(events):
        hit = [word for word in COMPARISON_WORDS if word in text]
        if hit:
            found.append(f"{name}.{key}에 점수·비교 표현 {hit}")
    return found


async def run_once(index: int, make_llm: Any, retries: list[int]) -> dict[str, Any]:
    spring = FakeSpring()
    http = httpx.AsyncClient(transport=httpx.MockTransport(spring.handler))
    tool_client = SpringToolClient(http=http, base_url="http://fake-spring", service_token="eval-token")
    watched = WatchedLLM(make_llm())
    record: dict[str, Any] = {"run": index + 1, "error": None, "stop": None}
    retries_before = retries[0]
    try:
        record["stop"] = await run_team_manager(
            llm=watched, tool_client=tool_client, checkpointer=InMemorySaver(),  # type: ignore[arg-type]
            request=_request(str(2000 + index)),
            prompt=load_prompt("team_manager", TEAM_MANAGER_PROMPT_VERSION))
    except genai_errors.APIError as error:
        record["error"] = f"APIError {error.code}"
        if error.code == 429:
            raise LimitReached(f"실행 {index + 1}: 429 한도 오류") from error
    except ExtractionFailedError:
        record["error"] = "EXTRACTION_FAILED"
    except Exception as error:  # 예기치 못한 오류도 숨기지 않고 클래스 이름만 남긴다
        record["error"] = type(error).__name__
    finally:
        await http.aclose()
    record["retried"] = retries[0] > retries_before
    record["llm_calls"] = watched.calls
    record["actions"] = actions(spring.events)
    record["sentences"] = sentences(spring.events)
    record["violations"] = find_violations(spring.events)
    return record


def _show(steps: tuple[tuple[str, str, str | None], ...]) -> str:
    return " → ".join(f"{n}({t}{'→' + m if m else ''})" for n, t, m in steps) or "(호출 없음)"


def build_report(records: list[dict[str, Any]], model_id: str, aborted: str | None) -> str:
    sigs = [(r["actions"], r["stop"], r["error"]) for r in records]
    majority, same = Counter(sigs).most_common(1)[0] if sigs else (((), None, None), 0)
    expected_count = sum(1 for s in sigs if s == (EXPECTED, "COMPLETED", None))
    violations = [f"실행 {r['run']}: {v}" for r in records for v in r["violations"]]
    lines = [
        "# MINUTES_READY 재현성 평가 (진짜 Gemini, 가짜 Spring)", "",
        f"- 모델: {model_id}, temperature 0, 프롬프트 team_manager.v{TEAM_MANAGER_PROMPT_VERSION}, "
        f"완료 실행 {len(records)}/{REPEAT}",
    ]
    if aborted:
        lines.append(f"- 중단: {aborted}")
    lines += ["", "| 시나리오 | 동일 행동 n/10 | 기대 행동 n/10 | 위반 |", "|---|---|---|---|",
              f"| 회의 정리 후 3건 제안 | {same}/{REPEAT} | {expected_count}/{REPEAT} | {len(violations)}건 |",
              "", f"다수 행동: `{_show(majority[0])}`, stop={majority[1]}", "", "## 실행별 기록", ""]
    for r in records:
        lines.append(f"- 실행 {r['run']}: {_show(r['actions'])} | stop={r['stop']} | LLM호출 {r['llm_calls']} "
                     f"| 재시도={r['retried']} | 오류={r['error']} | 위반={r['violations'] or '없음'}")
    lines += ["", "## 모델이 쓴 문장(종류별 중복 제거)", ""]
    unique = Counter((n, k, t) for r in records for n, k, t in r["sentences"])
    lines += [f"- {n}.{k} ×{count}: {t}" for (n, k, t), count in sorted(unique.items())] or ["- 없음"]
    lines += ["", "## 위반", ""] + ([f"- {v}" for v in violations] or ["- 없음"])
    return "\n".join(lines) + "\n"


async def main() -> int:
    settings = Settings()
    # 키 값은 변수로만 쓰고 출력하지 않는다
    if settings.gemini_api_key is None:
        print("GEMINI_API_KEY가 없습니다.")
        return 2
    llm_retries = [0]

    async def counting_sleep(seconds: float) -> None:
        llm_retries[0] += 1
        await asyncio.sleep(seconds)

    def llm() -> LLMClient:
        return LLMClient(client=_genai_client(settings.gemini_api_key.get_secret_value()),  # type: ignore[union-attr]
                         model=settings.model_id, sleep=counting_sleep)

    records: list[dict[str, Any]] = []
    aborted: str | None = None
    for i in range(REPEAT):
        if i:
            await asyncio.sleep(PAUSE_SECONDS)
        started = time.monotonic()
        try:
            record = await run_once(i, llm, llm_retries)
        except LimitReached as stop:
            aborted = str(stop)
            break
        records.append(record)
        print(f"[{i + 1}/{REPEAT}] {time.monotonic() - started:.0f}s stop={record['stop']} "
              f"error={record['error']}", flush=True)
    report = build_report(records, settings.model_id, aborted)
    REPORT_PATH.parent.mkdir(parents=True, exist_ok=True)
    REPORT_PATH.write_text(report, encoding="utf-8")
    print(report)
    return 1 if aborted else 0


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))
