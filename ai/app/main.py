"""FastAPI 앱 진입점.

`uvicorn app.main:app`으로 띄우면 uvicorn(톰캣 역할)이 아래 app 객체를 실행한다.
Spring의 main 클래스와 컨트롤러를 합친 파일이다. 지금은 상태 확인 주소 하나만 있고,
Spring이 AI 작업을 요청하는 주소는 이후 시나리오 작업에서 추가한다.
"""

from fastapi import FastAPI

app = FastAPI(title="팀플메이트 AI 서버")


# @app.get("/health")는 Spring의 @GetMapping("/health")
@app.get("/health")
async def health() -> dict[str, str]:
    """상태 확인. 외부 서비스에 접속하지 않는다."""
    # 딕셔너리를 돌려주면 FastAPI가 JSON으로 바꿔 준다
    return {"status": "ok"}
