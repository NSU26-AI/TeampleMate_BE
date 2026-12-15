"""시간표 이미지 읽기 정확도 평가: 진짜 Gemini로 정답을 아는 이미지를 여러 번 읽혀 시각 오차를 잰다 (ai-eval).

실행(사용자가 요청할 때만, 실제 Gemini 호출이 일어난다):
    cd ai && uv run python -m app.eval.timetable_read_eval --prompt-version 2 --repeat 3
    # 로컬 전용: 개인 캡처를 정답 JSON과 비교 (저장소에 넣지 않는다)
    cd ai && uv run python -m app.eval.timetable_read_eval --prompt-version 2 --repeat 3 \
        --real-image /tmp/마스킹한_캡처.png --real-truth /tmp/정답.json

pytest는 이 파일을 수집하지 않는다(testpaths가 tests/ 뿐이다). import만으로는 아무것도 부르지 않는다.
채점 함수(score_case 등)는 네트워크 없이 tests/test_timetable_read_eval.py가 검증한다.

무엇이 진짜이고 무엇이 가짜인가
    진짜  LLMClient(ai/.env의 GEMINI_API_KEY, MODEL_ID, temperature 0), 서버가 쓰는 run_timetable_parse와
          지정한 버전의 timetable_parse 프롬프트
    가짜  없음. 이미지는 tests/fixtures/timetable/의 가상 시간표(개인정보 없음)다

채점
    읽은 수업을 정답과 (요일, 과목명)으로 맞춘다. 과목명은 공백을 뺀 뒤 완전히 같거나, 같은 요일에서
    유사도가 높으면 같은 수업으로 본다. 맞은 수업의 시작·종료 시각이 정답과 허용 오차(기본 ±10분) 안이면
    그 시각은 정확하다. 못 찾은 수업은 시작·종료 둘 다 틀린 것으로 센다.
    정확도 = 정확한 시각 수 / (정답 수업 수 x 2 x 반복 횟수)

호출 상한: --budget(기본 60)을 넘기지 않는다. 실제 SDK 호출을 세며(LLMClient의 자동 재시도 포함),
--ledger 파일에 누적해 여러 번 실행해도 합계가 상한을 넘지 않게 한다.

프라이버시: API 키는 출력·보고서 어디에도 쓰지 않는다. 가상 이미지만 기본으로 보낸다.
"""

import argparse
import asyncio
import base64
import difflib
import json
import sys
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from google.genai import errors as genai_errors

from app.config import Settings
from app.deps import _genai_client
from app.llm.client import ExtractionFailedError, LLMClient
from app.nodes.timetable_parser import NoValidTimetableContentError, run_timetable_parse
from app.prompts import load_prompt
from app.schemas.timetable import TimetableParseRequest

FIXTURE_DIR = Path(__file__).resolve().parents[2] / "tests/fixtures/timetable"
# 무료 키의 분당 호출 한도를 덜 건드리려고 호출 사이에 쉰다(결과에는 영향이 없다)
PAUSE_SECONDS = 15
RETRY_PAUSE_SECONDS = 45
DEFAULT_TOLERANCE_MIN = 10
DEFAULT_BUDGET = 60
# 같은 요일에서 과목명이 이 값 이상 비슷하면 같은 수업으로 본다(모델이 글자를 한두 개 틀리게 읽는 경우)
TITLE_SIMILARITY = 0.6


class BudgetExceeded(Exception):
    """Gemini 호출 상한에 닿았다. 그때까지의 결과만 보고한다."""


# ───────────────────────── 채점(네트워크 없음) ─────────────────────────

def to_minutes(clock: str) -> int:
    """'HH:mm' 문자열을 자정부터의 분으로 바꾼다."""
    return int(clock[:2]) * 60 + int(clock[3:])


def _norm(title: str) -> str:
    return "".join(title.split())


@dataclass
class EventScore:
    """정답 수업 하나의 채점 결과. got_*가 None이면 읽은 목록에서 못 찾은 수업이다."""

    title: str
    day: int
    truth_start: str
    truth_end: str
    got_start: str | None
    got_end: str | None
    start_error: int | None  # 읽은 값 - 정답 (분). 못 찾았으면 None
    end_error: int | None
    start_ok: bool
    end_ok: bool


@dataclass
class CaseScore:
    events: list[EventScore] = field(default_factory=list)
    extra_titles: list[str] = field(default_factory=list)  # 정답에 없는데 읽은 수업


def score_case(
    truth: list[dict[str, Any]], got: list[dict[str, Any]], tolerance: int = DEFAULT_TOLERANCE_MIN
) -> CaseScore:
    """정답과 읽은 수업 목록(둘 다 title/dayOfWeek/startTime/endTime dict)을 맞춰 채점한다."""
    unused = list(got)
    score = CaseScore()
    for t in truth:
        match = next(
            (g for g in unused if g["dayOfWeek"] == t["dayOfWeek"] and _norm(g["title"]) == _norm(t["title"])),
            None,
        )
        if match is None:
            # 과목명을 한두 글자 틀리게 읽은 경우: 같은 요일에서 가장 비슷한 것을 고른다
            ranked = sorted(
                (g for g in unused if g["dayOfWeek"] == t["dayOfWeek"]),
                key=lambda g: difflib.SequenceMatcher(None, _norm(g["title"]), _norm(t["title"])).ratio(),
                reverse=True,
            )
            if ranked and difflib.SequenceMatcher(
                None, _norm(ranked[0]["title"]), _norm(t["title"])
            ).ratio() >= TITLE_SIMILARITY:
                match = ranked[0]
        if match is not None:
            unused.remove(match)
            se = to_minutes(match["startTime"]) - to_minutes(t["startTime"])
            ee = to_minutes(match["endTime"]) - to_minutes(t["endTime"])
            score.events.append(EventScore(
                t["title"], t["dayOfWeek"], t["startTime"], t["endTime"],
                match["startTime"], match["endTime"], se, ee, abs(se) <= tolerance, abs(ee) <= tolerance))
        else:
            score.events.append(EventScore(
                t["title"], t["dayOfWeek"], t["startTime"], t["endTime"], None, None, None, None, False, False))
    score.extra_titles = [g["title"] for g in unused]
    return score


def accuracy(scores: list[CaseScore]) -> tuple[int, int]:
    """(정확한 시각 수, 전체 시각 수). 수업 하나에 시각이 시작·종료 둘이다."""
    ok = sum(e.start_ok + e.end_ok for s in scores for e in s.events)
    return ok, 2 * sum(len(s.events) for s in scores)


# ───────────────────────── 호출 수 세기 ─────────────────────────

class CallCounter:
    """SDK 호출 수를 세고 상한을 넘기면 호출 전에 막는다. 값은 ledger 파일에 누적한다."""

    def __init__(self, budget: int, ledger: Path | None) -> None:
        self.budget = budget
        self.ledger = ledger
        self.this_run = 0
        self.before = int(ledger.read_text().strip() or 0) if ledger and ledger.exists() else 0

    @property
    def total(self) -> int:
        return self.before + self.this_run

    def hit(self) -> None:
        if self.total >= self.budget:
            raise BudgetExceeded(f"Gemini 호출 상한 {self.budget}회에 닿았습니다")
        self.this_run += 1
        if self.ledger:
            self.ledger.write_text(str(self.total))


def counting_llm(settings: Settings, counter: CallCounter) -> LLMClient:
    """SDK의 generate_content를 감싸 호출마다 센다. 내용은 바꾸지 않고 그대로 넘긴다."""
    sdk = _genai_client(settings.gemini_api_key.get_secret_value())  # type: ignore[union-attr]
    original = sdk.aio.models.generate_content

    async def counted(*args: Any, **kwargs: Any) -> Any:
        counter.hit()
        return await original(*args, **kwargs)

    sdk.aio.models.generate_content = counted  # type: ignore[method-assign]
    return LLMClient(client=sdk, model=settings.model_id)


# ───────────────────────── 실행과 보고서 ─────────────────────────

@dataclass
class Case:
    name: str
    image: Path
    truth: list[dict[str, Any]]
    real: bool = False


def load_cases(real_image: Path | None, real_truth: Path | None) -> list[Case]:
    cases = [
        Case(png.stem, png, json.loads(png.with_suffix(".json").read_text(encoding="utf-8"))["events"])
        for png in sorted(FIXTURE_DIR.glob("case_*.png"))
    ]
    if real_image and real_truth:
        cases.append(Case("real", real_image, json.loads(real_truth.read_text(encoding="utf-8"))["events"], True))
    return cases


async def read_once(llm: LLMClient, case: Case, prompt: Any) -> tuple[list[dict[str, Any]] | None, str | None]:
    """한 번 읽는다. (읽은 수업 dict 목록, 오류 이름). 오류는 숨기지 않고 이름만 돌려준다."""
    request = TimetableParseRequest(
        mimeType="image/png", imageBase64=base64.b64encode(case.image.read_bytes()).decode())
    try:
        result = await run_timetable_parse(llm, request, prompt=prompt)
    except NoValidTimetableContentError:
        return None, "NO_VALID_CONTENT"
    except ExtractionFailedError:
        return None, "EXTRACTION_FAILED"
    return [e.model_dump(by_alias=True) for e in result.events], None


def build_report(
    results: dict[str, list[tuple[CaseScore | None, str | None]]],
    cases: list[Case], version: int, repeat: int, model_id: str, tolerance: int,
    calls: int, aborted: str | None,
) -> str:
    lines = [
        f"# 시간표 읽기 평가 (진짜 Gemini): timetable_parse.v{version}", "",
        f"- 모델 {model_id}, temperature 0, 허용 오차 ±{tolerance}분, 사례당 {repeat}회, Gemini 호출 {calls}회",
    ]
    if aborted:
        lines.append(f"- 중단: {aborted}")
    lines += ["", "| 사례 | 구분 | 시각 정확도 | 수업 전체 정확 | 읽기 실패 |", "|---|---|---|---|---|"]
    groups: dict[bool, list[CaseScore]] = {False: [], True: []}
    for case in cases:
        runs = results.get(case.name, [])
        scores = [s for s, _ in runs if s is not None]
        ok, total = accuracy(scores)
        n_events = sum(len(s.events) for s in scores)
        full_events = sum(e.start_ok and e.end_ok for s in scores for e in s.events)
        failed = sum(1 for _, err in runs if err)
        groups[case.real] += scores
        pct = f"{ok}/{total} ({100 * ok / total:.0f}%)" if total else "-"
        lines.append(f"| {case.name} | {'실제' if case.real else '가상'} | {pct} | "
                     f"{full_events}/{n_events} | {failed}/{len(runs)} |")
    for real, label in ((False, "가상 합계"), (True, "실제 합계")):
        ok, total = accuracy(groups[real])
        if total:
            lines.append(f"| **{label}** | | **{ok}/{total} ({100 * ok / total:.0f}%)** | | |")
    lines += ["", "## 틀린 칸 (사례, 수업, 정답 → 읽은 값 [오차 분], 틀린 횟수/반복)", ""]
    wrong_lines = []
    for case in cases:
        scores = [s for s, _ in results.get(case.name, []) if s is not None]
        for idx, t in enumerate(case.truth):
            bad = [s.events[idx] for s in scores if not (s.events[idx].start_ok and s.events[idx].end_ok)]
            if bad:
                shown = "; ".join(
                    f"{e.got_start or '없음'}–{e.got_end or '없음'}"
                    + (f" [{e.start_error:+d}/{e.end_error:+d}]" if e.start_error is not None else "")
                    for e in bad)
                wrong_lines.append(f"- {case.name} | {t['title']}(요일{t['dayOfWeek']}) "
                                   f"{t['startTime']}–{t['endTime']} → {shown} ({len(bad)}/{len(scores)})")
    lines += wrong_lines or ["- 없음"]
    extras = [f"{c.name}: {x}" for c in cases for s, _ in results.get(c.name, []) if s for x in s.extra_titles]
    if extras:
        lines += ["", "## 정답에 없는데 읽은 수업", ""] + [f"- {x}" for x in sorted(set(extras))]
    return "\n".join(lines) + "\n"


async def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--prompt-version", type=int, required=True)
    parser.add_argument("--repeat", type=int, default=3)
    parser.add_argument("--tolerance", type=int, default=DEFAULT_TOLERANCE_MIN)
    parser.add_argument("--budget", type=int, default=DEFAULT_BUDGET)
    parser.add_argument("--ledger", type=Path, help="누적 호출 수를 적는 파일(여러 실행의 합계 상한용)")
    parser.add_argument("--real-image", type=Path)
    parser.add_argument("--real-truth", type=Path)
    parser.add_argument("--only", help="이 이름이 들어간 사례만(쉼표 구분)")
    args = parser.parse_args()

    settings = Settings()
    # 키 값은 변수로만 쓰고 출력하지 않는다
    if settings.gemini_api_key is None:
        print("GEMINI_API_KEY가 없습니다.")
        return 2
    cases = load_cases(args.real_image, args.real_truth)
    if args.only:
        wanted = args.only.split(",")
        cases = [c for c in cases if any(w in c.name for w in wanted)]
    prompt = load_prompt("timetable_parse", args.prompt_version)
    counter = CallCounter(args.budget, args.ledger)
    llm = counting_llm(settings, counter)

    results: dict[str, list[tuple[CaseScore | None, str | None]]] = {c.name: [] for c in cases}
    aborted: str | None = None
    first = True
    try:
        for case in cases:
            for i in range(args.repeat):
                if not first:
                    await asyncio.sleep(PAUSE_SECONDS)
                first = False
                started = time.monotonic()
                try:
                    got, error = await read_once(llm, case, prompt)
                except genai_errors.ServerError:
                    # 모델의 일시 장애(503 등)는 한 번만 쉬었다가 다시 부른다. 이것도 호출 수에 센다
                    await asyncio.sleep(RETRY_PAUSE_SECONDS)
                    got, error = await read_once(llm, case, prompt)
                # 읽기 실패(오류)도 정답을 하나도 못 맞힌 것으로 채점해 분모에 넣는다
                score = score_case(case.truth, got or [], args.tolerance)
                results[case.name].append((score, error))
                print(f"[{case.name} {i + 1}/{args.repeat}] {time.monotonic() - started:.0f}s error={error}",
                      flush=True)
    except BudgetExceeded as stop:
        aborted = str(stop)
    except Exception as error:  # 한도(429) 등 통신 오류는 숨기지 않고 이름만 남기고 중단한다
        aborted = f"{type(error).__name__}: {getattr(error, 'code', '')}"
    print(build_report(results, cases, args.prompt_version, args.repeat, settings.model_id,
                       args.tolerance, counter.this_run, aborted))
    print(f"누적 Gemini 호출: {counter.total}/{args.budget}")
    return 1 if aborted else 0


if __name__ == "__main__":
    sys.exit(asyncio.run(main()))
