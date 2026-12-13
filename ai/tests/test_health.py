"""상태 확인(/health) 테스트. 대상 모듈은 app.main(FastAPI 앱)이다.

FastAPI의 TestClient는 서버를 띄우지 않고 HTTP 요청을 흉내 낸다(Spring의 MockMvc와 비슷).
테스트 함수 안에서 app을 import하는 것은 conftest의 설정 격리가 적용된 뒤에 읽기 위해서다.
"""

from fastapi.testclient import TestClient


def test_health_는_키_없이_200() -> None:
    """외부 키나 접속 정보가 하나도 없어도 서버가 뜨고 /health는 200이다.

    막는 사고: 키나 DB가 없는 환경에서 서버가 시작하지 못하거나, 상태 확인이 외부 서비스에
    의존해 헬스 체크가 실패하는 것.
    """
    from app.main import app

    # with 블록으로 열어야 시작 처리(lifespan)까지 검증한다
    with TestClient(app) as client:
        response = client.get("/health")

    assert response.status_code == 200
    assert response.json() == {"status": "ok"}
