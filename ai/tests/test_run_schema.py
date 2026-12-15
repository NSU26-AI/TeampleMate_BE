"""RunRequest/RunResponse(app.schemas.run) 검증 테스트.

Spring이 AI 서버에 보내는 실행 요청의 계약이다. 막는 사고: 잘못된 ID나 정해지지 않은 필드가
그대로 통과해 다른 방·다른 실행에 도구가 호출되거나, 고충 원문이 context로 새어 들어오는 것.
"""

from typing import Any

import pytest
from pydantic import ValidationError

from app.schemas.run import RunRequest, RunResponse


def _body(**overrides: Any) -> dict[str, Any]:
    """정상 요청 본문(camelCase). overrides로 일부 값을 바꾼다."""
    body: dict[str, Any] = {
        "runId": "101",
        "roomId": "7",
        "trigger": "REPLY",
        "triggerKey": "reply:55",
        "visibility": "TEAM",
        "threadId": "room:7",
        "context": {"replyMessageId": "55"},
    }
    body.update(overrides)
    return body


def test_정상_요청은_camelCase_필드로_읽힌다() -> None:
    """runId, roomId, trigger, triggerKey, visibility, threadId, context를 받는다."""
    request = RunRequest.model_validate(_body())

    assert request.run_id == "101"
    assert request.room_id == "7"
    assert request.trigger == "REPLY"
    assert request.trigger_key == "reply:55"
    assert request.visibility == "TEAM"
    assert request.thread_id == "room:7"
    assert request.context == {"replyMessageId": "55"}


def test_context를_생략하면_빈_딕셔너리다() -> None:
    """context 기본값은 {}이고, 요청끼리 같은 객체를 공유하지 않는다."""
    body = _body()
    del body["context"]

    first = RunRequest.model_validate(body)
    second = RunRequest.model_validate(body)

    assert first.context == {}
    assert first.context is not second.context


def test_privateMemberId는_선택이고_PRIVATE을_받는다() -> None:
    """privateMemberId는 생략 가능하고, 주면 ID 형식이어야 한다."""
    assert RunRequest.model_validate(_body()).private_member_id is None

    request = RunRequest.model_validate(
        _body(visibility="PRIVATE", privateMemberId="3", threadId="room:7:private:3")
    )

    assert request.visibility == "PRIVATE"
    assert request.private_member_id == "3"


@pytest.mark.parametrize("field", ["runId", "roomId", "privateMemberId"])
@pytest.mark.parametrize(
    "bad", ["0", "01", "", "abc", "-1", "1" * 19, 42], ids=repr
)
def test_ID_필드는_Spring과_같은_형식만_받는다(field: str, bad: Any) -> None:
    """[1-9][0-9]{0,17} 문자열만 통과한다. 숫자형, 0 시작, 19자리는 거절한다."""
    with pytest.raises(ValidationError):
        RunRequest.model_validate(_body(**{field: bad}))


def test_18자리_ID는_받는다() -> None:
    """경계값: 18자리는 통과한다."""
    request = RunRequest.model_validate(_body(runId="9" * 18))

    assert request.run_id == "9" * 18


def test_visibility는_TEAM과_PRIVATE만_받는다() -> None:
    """다른 값(PUBLIC, 소문자)은 거절한다."""
    for bad in ("PUBLIC", "team", ""):
        with pytest.raises(ValidationError):
            RunRequest.model_validate(_body(visibility=bad))


@pytest.mark.parametrize("field", ["runId", "roomId", "trigger", "triggerKey", "visibility", "threadId"])
def test_필수_필드가_빠지면_거절한다(field: str) -> None:
    """context와 privateMemberId 외에는 모두 필수다."""
    body = _body()
    del body[field]

    with pytest.raises(ValidationError):
        RunRequest.model_validate(body)


def test_정해지지_않은_필드는_거절한다() -> None:
    """extra="forbid": 고충 원문 같은 값이 최상위 필드로 들어와도 받지 않는다."""
    with pytest.raises(ValidationError):
        RunRequest.model_validate(_body(complaintText="원문"))


@pytest.mark.parametrize("context", [{"taskId": 5}, {"taskId": None}, ["taskId"], "x"], ids=repr)
def test_context는_문자열_값의_딕셔너리만_받는다(context: Any) -> None:
    """dict[str, str]이 아니면 거절한다."""
    with pytest.raises(ValidationError):
        RunRequest.model_validate(_body(context=context))


def test_RunResponse는_camelCase로_직렬화한다() -> None:
    """stopReason, modelId, promptVersion을 응답 JSON 키로 쓴다."""
    response = RunResponse(
        stop_reason="COMPLETED", model_id="gemini-3.5-flash-lite", prompt_version="team_manager.v1"
    )

    assert response.model_dump(by_alias=True) == {
        "stopReason": "COMPLETED",
        "modelId": "gemini-3.5-flash-lite",
        "promptVersion": "team_manager.v1",
    }


def test_Spring이_보내는_TEAM_본문은_privateMemberId_null이어도_통과한다() -> None:
    """Spring 어댑터가 실제로 보내는 JSON 모양(HttpAgentRunnerAdapterTest가 고정)이 통과해야 한다."""
    body = {
        "runId": "101", "roomId": "7", "trigger": "HOURLY",
        "triggerKey": "hourly:2026-12-14T10", "visibility": "TEAM",
        "privateMemberId": None, "threadId": "room:7", "context": {},
    }

    request = RunRequest.model_validate(body)

    assert request.private_member_id is None


def test_PRIVATE에는_privateMemberId가_필수이고_TEAM에는_값을_줄_수_없다() -> None:
    """짝이 안 맞으면 거절한다. 다른 사람의 1:1 대화가 팀 실행에 섞이는 것을 막는다."""
    with pytest.raises(ValidationError):
        RunRequest.model_validate(_body(visibility="PRIVATE", threadId="room:7:private:3"))
    with pytest.raises(ValidationError):
        RunRequest.model_validate(
            _body(visibility="PRIVATE", privateMemberId=None, threadId="room:7:private:3")
        )
    with pytest.raises(ValidationError):
        RunRequest.model_validate(_body(privateMemberId="3"))


@pytest.mark.parametrize("field,bad", [
    ("triggerKey", "x" * 151), ("triggerKey", "a b"), ("triggerKey", "a\nb"),
    ("threadId", "room:7:other"), ("threadId", "room:abc"), ("threadId", "room:7\n"),
])
def test_triggerKey와_threadId는_길이와_형식을_제한한다(field: str, bad: str) -> None:
    """허용 문자 밖이거나 너무 길면 거절한다."""
    with pytest.raises(ValidationError):
        RunRequest.model_validate(_body(**{field: bad}))


@pytest.mark.parametrize("field", ["runId", "roomId"])
def test_runId와_roomId는_null을_거절한다(field: str) -> None:
    """필수 ID는 null이면 안 된다(privateMemberId만 null 허용)."""
    with pytest.raises(ValidationError):
        RunRequest.model_validate(_body(**{field: None}))


def test_thread와_공개_범위가_맞으면_통과한다() -> None:
    """Spring 모양 본문: TEAM은 room:{roomId}, PRIVATE은 room:{roomId}:private:{memberId}."""
    team = RunRequest.model_validate(_body(privateMemberId=None))
    private = RunRequest.model_validate(
        _body(visibility="PRIVATE", privateMemberId="3", threadId="room:7:private:3")
    )

    assert team.thread_id == "room:7"
    assert private.thread_id == "room:7:private:3"


@pytest.mark.parametrize("overrides", [
    {"threadId": "room:7:private:3"},  # TEAM인데 1:1 thread
    {"visibility": "PRIVATE", "privateMemberId": "3", "threadId": "room:7"},  # PRIVATE인데 팀 thread
    {"visibility": "PRIVATE", "privateMemberId": "3", "threadId": "room:7:private:99"},  # 다른 멤버
    {"threadId": "room:8"},  # 다른 방 (TEAM)
    {"visibility": "PRIVATE", "privateMemberId": "3", "threadId": "room:8:private:3"},  # 다른 방 (PRIVATE)
], ids=["team-private-thread", "private-team-thread", "private-other-member", "team-other-room",
        "private-other-room"])
def test_thread가_공개_범위와_어긋나면_거절한다(overrides: dict[str, Any]) -> None:
    """팀 실행이 1:1 체크포인트를 쓰거나 다른 제보자 thread로 가는 것을 막는다."""
    with pytest.raises(ValidationError):
        RunRequest.model_validate(_body(**overrides))


def test_context의_nowAt은_문자열_그대로_받는다() -> None:
    """Spring→AI 계약: claim이 넣는 nowAt(서버 현재 시각)이 context에 실려 와도 요청이 검증을 통과한다."""
    request = RunRequest.model_validate(_body(context={"nowAt": "2026-12-14T11:00:00Z"}))

    assert request.context == {"nowAt": "2026-12-14T11:00:00Z"}


# ---------- 고충 처리 실행 COMPLAINT_BATCH (#51) ----------

def _complaint_body(**overrides: Any) -> dict[str, Any]:
    """고충 처리 실행의 정상 요청 본문."""
    body = _body(
        trigger="COMPLAINT_BATCH",
        triggerKey="complaint-5",
        visibility="PRIVATE",
        privateMemberId="3",
        threadId="room:7:private:3:complaint:5",
        context={"complaintId": "5", "category": "DELAY", "summary": "마감 지연"},
    )
    body.update(overrides)
    return body


def test_고충_처리_요청은_고충별_thread로_통과한다() -> None:
    """COMPLAINT_BATCH는 PRIVATE이고 threadId가 complaint_thread_id와 같으면 받는다."""
    request = RunRequest.model_validate(_complaint_body())

    assert request.thread_id == "room:7:private:3:complaint:5"
    assert request.context["complaintId"] == "5"


@pytest.mark.parametrize("overrides", [
    {"context": {"complaintId": "6"}},  # thread와 다른 고충
    {"context": {"category": "DELAY"}},  # complaintId 없음
    {"context": {}},
    {"context": {"complaintId": "05"}},  # ID 형식 아님
    {"context": {"complaintId": ""}},
    {"threadId": "room:7:private:3"},  # 고충 접미사 없는 1:1 thread
    {"threadId": "room:7:private:4:complaint:5"},  # 다른 팀원
    {"threadId": "room:8:private:3:complaint:5"},  # 다른 방
    {"visibility": "TEAM", "privateMemberId": None, "threadId": "room:7"},  # 팀 실행으로 처리
    {"visibility": "TEAM", "privateMemberId": None},  # TEAM인데 고충 thread
    {"privateMemberId": None},
], ids=["other-complaint", "no-complaintId", "empty-context", "bad-id", "empty-id",
        "plain-private-thread", "other-member", "other-room", "team", "team-complaint-thread",
        "no-member"])
def test_고충_처리_요청이_어긋나면_거절한다(overrides: dict[str, Any]) -> None:
    """다른 고충·다른 사람의 thread를 잇거나 고충을 팀 실행으로 돌리는 것을 막는다."""
    # 대조군: 고치지 않은 본문은 통과해야 거절 이유가 overrides뿐이다
    RunRequest.model_validate(_complaint_body())

    with pytest.raises(ValidationError):
        RunRequest.model_validate(_complaint_body(**overrides))


@pytest.mark.parametrize("overrides", [
    {"threadId": "room:7:private:3:complaint:5", "context": {"complaintId": "5"}},
    {"visibility": "PRIVATE", "privateMemberId": "3",
     "threadId": "room:7:private:3:complaint:5", "context": {"complaintId": "5"}},
], ids=["team", "private"])
def test_다른_트리거는_고충_thread를_쓸_수_없다(overrides: dict[str, Any]) -> None:
    """다른 트리거의 thread 규칙은 그대로다. 대기 중인 고충 체크포인트에 끼어들 수 없다."""
    with pytest.raises(ValidationError):
        RunRequest.model_validate(_body(**overrides))
