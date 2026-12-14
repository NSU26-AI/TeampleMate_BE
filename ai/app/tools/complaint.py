"""고충 처리 실행(COMPLAINT_BATCH)의 도구 실행기. 검토·승인 게이트웨이를 겸한다.

누가 부르나: 팀 매니저 그래프(app/graphs/team_manager.py)가 execute 자리에 이 객체를 끼워 쓴다
(SpringToolClient.call_tool과 시그니처가 같다).
무엇을 부르나: SpringToolClient의 post()와 call_tool(). 도메인 데이터는 Spring만 바꾼다.

이 파일이 하는 일은 "모델이 정하면 안 되는 값"을 채우는 것이다.

    review_proposal   A106(초안 저장) → A107(독립 검토). 고충 ID는 실행 문맥에서 온다
    create_rule_vote  게시할 제안(ID, 버전, 내용 해시)을 실행 문맥에서 채운다
    request_approval  A108(제보자 승인 대기). 도구가 아니라 그래프의 단계다
    그 밖의 도구       그대로 위임한다

검토 통과, 제보자 승인, 게시 조건은 Spring이 DB 기록으로 다시 확인한다(CLAUDE.md 7절).
프라이버시: 문맥 값(고충 요약 등)은 요청 본문, 로그, 예외 메시지에 넣지 않는다(ai.md 6절).
"""

from typing import Any

import httpx

from app.tools.client import SpringToolClient, ToolError

_PROPOSALS_PATH = "/internal/v1/rule-proposals"

# A107은 Spring이 AI 검토(/internal/v1/.../review)를 동기로 부른 뒤 답한다. Spring이 그 호출을
# 90초까지 기다리므로(AiServerConfig), 기본값(30초)으로는 결과를 받기 전에 끊길 수 있다.
# 30.0은 연결·전송 등의 제한이고, read(응답 대기)만 120초로 늘린다
_REVIEW_TIMEOUT = httpx.Timeout(30.0, read=120.0)


class ComplaintExecute:
    """고충 실행 하나의 도구 실행기. 실행마다 그 실행의 context로 새로 만든다."""

    def __init__(self, client: SpringToolClient, context: dict[str, str]) -> None:
        """
        Args:
            client: Spring 내부 API 클라이언트
            context: Spring이 보낸 실행 문맥. complaintId가 있고, 승인 뒤 재개하면
                proposalId, proposalVersion, contentHash가 더해진다(값은 모두 문자열)
        """
        self._client = client
        self._context = context

    async def __call__(
        self,
        name: str,
        payload: dict[str, Any],
        *,
        run_id: str,
        room_id: str,
        step: int,
        is_write: bool,
    ) -> Any:
        """도구 하나를 실행한다. __call__이 있으면 객체를 함수처럼 부를 수 있다.

        Args:
            name: 도구 이름
            payload: 검증을 마친 모델의 도구 인자
            run_id, room_id, step, is_write: SpringToolClient.call_tool과 같다

        Raises:
            ToolError: Spring의 거절, 또는 문맥에 필요한 값이 없음(409 INVALID_STATE)
            ToolResultUnknownError: 쓰기가 반영됐는지 알 수 없음
        """
        if name == "review_proposal":
            return await self._review_proposal(payload, run_id=run_id, room_id=room_id, step=step)
        if name == "create_rule_vote":
            # 뒤에 쓴 값이 이기므로 모델 인자에 무엇이 있든 문맥의 제안이 게시 대상이다
            payload = {**payload, **self._approved_proposal()}
        return await self._client.call_tool(
            name, payload, run_id=run_id, room_id=room_id, step=step, is_write=is_write
        )

    async def request_approval(
        self, proposal: dict[str, Any], *, run_id: str, room_id: str
    ) -> Any:
        """A108: 검토를 통과한 제안을 제보자 승인 대기에 올린다.

        Args:
            proposal: review_proposal 결과의 proposal {proposalId, version, contentHash}

        Returns:
            openapi의 Approval. status가 PENDING이면 승인을 기다려야 한다

        Raises:
            ToolError: Spring이 거절함(검토를 통과하지 않은 제안 등)
            ToolResultUnknownError: 승인 대기에 들어갔는지 알 수 없음
        """
        proposal_id = proposal["proposalId"]
        return await self._client.post(
            f"{_PROPOSALS_PATH}/{proposal_id}/approval-requests",
            proposal,
            run_id=run_id,
            room_id=room_id,
            # 노드가 다시 실행돼도 같은 제안·버전이면 같은 키다
            key=f"{run_id}:approval:{proposal_id}:{proposal['version']}",
            is_write=True,
        )

    async def _review_proposal(
        self, args: dict[str, Any], *, run_id: str, room_id: str, step: int
    ) -> dict[str, Any]:
        """초안을 저장(A106)한 뒤 독립 검토(A107)를 받는다.

        둘 다 is_write=False다. 팀에 보이는 효과가 없어 쓰기 3회에 들지 않고(API 명세 6절),
        실패하면 ToolError를 모델에게 돌려줘 다음 판단을 하게 한다. 키는 run_id와 step으로
        정해 재개 때 다시 실행돼도 같은 값이다.

        Returns:
            {"passed", "failureReasons", "proposal": {proposalId, version, contentHash}}
        """
        complaint_id = self._context.get("complaintId")
        if not complaint_id:
            raise ToolError(409, "INVALID_STATE", "처리할 고충이 없습니다")

        # A106은 정의하지 않은 필드를 거절하므로 reasonSummary를 싣지 않는다.
        # 고충 원문과 요약도 보내지 않는다. 근거(evidenceIds)는 Spring이 직접 다시 조회한다
        draft = await self._client.post(
            _PROPOSALS_PATH,
            {
                "source": "COMPLAINT",
                "complaintId": complaint_id,
                "text": args["text"],
                "options": args["options"],
                "evidenceIds": [],
            },
            run_id=run_id,
            room_id=room_id,
            key=f"{run_id}:{step}:draft",
            is_write=False,
        )
        # 초안이 거절되면 위에서 예외가 나므로 검토는 저장된 초안에만 부른다
        proposal = {
            "proposalId": draft["id"],
            "version": draft["version"],
            "contentHash": draft["contentHash"],
        }
        # 판정은 Spring이 검토 에이전트를 불러 정한다. 매니저는 결과를 낼 수 없다(ai.md 5절)
        reason = {k: args[k] for k in ("reasonSummary",) if k in args}
        review = await self._request_review(
            {**proposal, **reason},
            run_id=run_id,
            room_id=room_id,
            key=f"{run_id}:{step}:review",
        )
        return {
            "passed": review["passed"],
            "failureReasons": review["failureReasons"],
            "proposal": proposal,
        }

    async def _request_review(
        self, body: dict[str, Any], *, run_id: str, room_id: str, key: str
    ) -> Any:
        """A107을 부르고, 결과를 못 받으면 같은 키·본문으로 한 번만 더 부른다.

        초안은 이미 저장됐는데 여기서 실패를 알리면 모델이 proposalId를 모른 채 초안을 다시
        내고, Spring이 그 초안을 거절해 고충 처리가 멈춘다. Spring은 이미 검토한 버전이면
        저장된 결과를 돌려주므로 다시 불러도 안전하다. is_write=True로 재시도하지 않는 이유는
        그러면 두 번 실패했을 때 결과 불명이 되어 실행 전체가 끝나기 때문이다.

        Raises:
            ToolError: 4xx(재시도하지 않음), 또는 두 번 모두 실패
        """
        path = f"{_PROPOSALS_PATH}/{body['proposalId']}/reviews"

        async def send() -> Any:
            return await self._client.post(
                path, body, run_id=run_id, room_id=room_id, key=key,
                is_write=False, timeout=_REVIEW_TIMEOUT,
            )

        try:
            return await send()
        except ToolError as error:
            # 4xx는 Spring이 판단해 거절한 것이라 다시 보내도 같다.
            # 통신 오류(0), 5xx, 읽지 못한 2xx만 다시 보낸다
            if 400 <= error.status_code < 500:
                raise
        return await send()

    def _approved_proposal(self) -> dict[str, Any]:
        """문맥의 승인된 제안을 A104 본문 모양으로 만든다.

        Raises:
            ToolError: 409 INVALID_STATE. 승인 전이라 문맥에 제안이 없거나 일부만 있음
        """
        proposal_id = self._context.get("proposalId")
        version = self._context.get("proposalVersion", "")
        content_hash = self._context.get("contentHash")
        # isdecimal을 먼저 확인해 int()가 문맥 값을 담은 ValueError를 내지 않게 한다
        if not proposal_id or not content_hash or not version.isdecimal():
            raise ToolError(409, "INVALID_STATE", "승인된 규칙 제안이 없어 투표를 열 수 없습니다")
        return {"proposalId": proposal_id, "version": int(version), "contentHash": content_hash}
