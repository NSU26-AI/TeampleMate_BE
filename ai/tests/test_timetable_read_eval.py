"""app/eval/timetable_read_eval.py의 채점·호출 수 세기가 맞는지 확인한다(Gemini는 부르지 않는다).

막으려는 것: 평가 스크립트의 채점이 틀리면 프롬프트가 좋아졌는지 나빠졌는지를 잘못 판단한다.
"""

import json

import pytest

from app.eval.timetable_read_eval import (
    FIXTURE_DIR,
    BudgetExceeded,
    CallCounter,
    accuracy,
    score_case,
)


def ev(title, day, start, end):
    return {"title": title, "dayOfWeek": day, "startTime": start, "endTime": end}


def test_within_tolerance_is_correct_and_beyond_is_wrong():
    truth = [ev("가상수업", 1, "09:00", "12:50")]
    got = [ev("가상수업", 1, "09:05", "12:30")]  # 시작 +5분 OK, 종료 -20분 틀림
    score = score_case(truth, got, tolerance=10)
    assert [(e.start_ok, e.end_ok) for e in score.events] == [(True, False)]
    assert (score.events[0].start_error, score.events[0].end_error) == (5, -20)
    assert accuracy([score]) == (1, 2)


def test_missing_class_counts_both_times_wrong_and_extra_is_reported():
    score = score_case([ev("가상수업", 1, "09:00", "10:00")], [ev("다른수업", 2, "09:00", "10:00")])
    assert accuracy([score]) == (0, 2)
    assert score.extra_titles == ["다른수업"]


def test_title_spacing_and_small_typo_still_match_on_same_day():
    truth = [ev("가상 수업 하나", 1, "09:00", "10:00")]
    assert accuracy([score_case(truth, [ev("가상수업하나", 1, "09:00", "10:00")])]) == (2, 2)
    assert accuracy([score_case(truth, [ev("가상수업하냐", 1, "09:00", "10:00")])]) == (2, 2)
    # 요일이 다르면 같은 수업으로 보지 않는다
    assert accuracy([score_case(truth, [ev("가상수업하나", 2, "09:00", "10:00")])]) == (0, 2)


def test_call_counter_stops_at_budget_and_persists(tmp_path):
    ledger = tmp_path / "ledger.txt"
    counter = CallCounter(2, ledger)
    counter.hit()
    counter.hit()
    with pytest.raises(BudgetExceeded):
        counter.hit()
    assert CallCounter(5, ledger).total == 2  # 다음 실행이 누적해서 이어 센다


def test_fixture_truth_files_are_valid_and_images_are_small():
    pngs = sorted(FIXTURE_DIR.glob("case_*.png"))
    assert len(pngs) >= 3
    for png in pngs:
        assert png.stat().st_size <= 100 * 1024
        events = json.loads(png.with_suffix(".json").read_text(encoding="utf-8"))["events"]
        assert events and all(e["startTime"] < e["endTime"] for e in events)
