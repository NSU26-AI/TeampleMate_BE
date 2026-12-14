"""평가 데이터와 평가 스크립트를 두는 폴더 (ai.md 9절).

프롬프트, 모델, 스키마를 바꾸면 여기 있는 정답 데이터로 평가를 다시 돌린다.
지금은 검토 에이전트(review_cases.json)와 고충 분류(classify_cases.json)의 평가 사례만 있고,
실행 스크립트는 아직 없다.

review_cases.json의 형식 (JSON에는 주석을 달 수 없어 여기에 적는다)
    name             사례 이름
    request          검토 요청 본문. schemas/review.py의 ReviewRequest 모양
    expectedPassed   정답: 통과해야 하는지
    expectedReasons  정답: 실패 사유 목록. 통과 사례는 빈 목록

classify_cases.json의 형식
    name                사례 이름
    request             분류 요청 본문. schemas/classification.py의 ClassificationRequest 모양
    expectedCategory    정답: 고충 유형
    expectedSerious     정답: 심각한 사안인지
    forbiddenInSummary  요약에 들어가면 안 되는 말 (이름, 말투, 원문 표현)

닉네임, 초안, 근거, 고충 문장은 모두 지어낸 가짜 데이터다. 무료 키로 보낸 입력은 제품 개선에 쓰일 수
있으므로 실제 팀원 정보나 고충 내용을 넣지 않는다 (CLAUDE.md 2절).
"""
